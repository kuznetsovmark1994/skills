using System;
using System.IO;
using System.Collections.Generic;
using System.Diagnostics;
using System.Linq;
using System.Management;
using System.Threading;
using System.Web.Script.Serialization;

sealed class ComponentState
{
    public string name, state, title, detail, statistics="", url="", agreementsUrl="";
    public int progress;
    internal string browserHelp="";
    public ComponentState(string n,string s,string t,string d){name=n;state=s;title=t;detail=d;}
}
sealed class HubComponents : IDisposable
{
    readonly ManualResetEvent stop=new ManualResetEvent(false);
    readonly bool manage;
    readonly ConnectionMonitor connection;
    Thread worker;
    readonly object gate=new object();
    ComponentState[] snapshot=Initial();
    DateTime nextStart=DateTime.MinValue, launched=DateTime.MinValue;
    int retries;
    internal static ComponentState[] Initial(){return new[]{new ComponentState("Прокси","starting","Проверяем соединение","Выбранные приложения"),new ComponentState("Запись","starting","Проверяем запись","Микрофон и системный звук")};}
    public HubComponents(bool manageProcesses,ConnectionMonitor connection=null){manage=manageProcesses;this.connection=connection;}
    public ComponentState[] Snapshot(){lock(gate)return (ComponentState[])snapshot.Clone();}
    public void Start(){worker=new Thread(Run){IsBackground=true,Name="Brain Hub components"};worker.Start();}
    static Dictionary<string,object> Read(string path){return new JavaScriptSerializer().Deserialize<Dictionary<string,object>>(File.ReadAllText(path));}
    internal static string Str(Dictionary<string,object> data,string key){object v;return data.TryGetValue(key,out v)?Convert.ToString(v):"";}
    internal static bool Fresh(Dictionary<string,object> data,string field,DateTime now,int seconds){DateTime t;return DateTime.TryParse(Str(data,field),out t) && (now.ToUniversalTime()-t.ToUniversalTime()).TotalSeconds>=-30 && (now.ToUniversalTime()-t.ToUniversalTime()).TotalSeconds<seconds;}
    internal static ComponentState ProxyState(Dictionary<string,object> data,DateTime now,HubSettings settings=null){
        if(!Fresh(data,"updated",now,35))return new ComponentState("Прокси","error","Нет свежего состояния","Соединение ещё не подтверждено");
        string status=Str(data,"status");
        bool external=settings!=null && settings.ExternalProxy;
        string exitIp=Str(data,"exitIp");
        bool verified=external?Str(data,"proxyPort")==settings.ProxyPort.ToString() && settings.AcceptsExit(exitIp)
            :Str(data,"xrayPid")!="0" && Str(data,"xrayPid")!="";
        if(status=="healthy" && verified && Fresh(data,"lastSuccess",now,65))return new ComponentState("Прокси","healthy",
            external && settings.IsFallbackExit(exitIp)?"Резервный прокси работает":"Соединение работает",
            external?"HTTPS через "+settings.ProxyUrl+" подтверждён":"Прокси приложений доступен");
        if(status=="paused")return new ComponentState("Прокси","disabled","Прокси на паузе","Отключён вручную");
        if(ProxyIncident.IsFailure(status))return new ComponentState("Прокси","error",Str(data,"detail"),"Повторяем проверку подключения");
        return new ComponentState("Прокси","starting","Проверяем соединение","Выбранные приложения");
    }
    internal static ComponentState ReadProxyState(string root,DateTime now){
        try{return ProxyState(Read(Path.Combine(root,"status.json")),now,HubSettings.Current);}
        catch(IOException){return ProxyState(new Dictionary<string,object>(),now);}
        catch(ArgumentException){return ProxyState(new Dictionary<string,object>(),now);}
    }
    internal static ComponentState AudioState(Dictionary<string,object> data,bool running,DateTime now,DateTime processStart){
        if(!running)return new ComponentState("Запись","error","Запись не запущена","Ожидаем автоматического восстановления");
        DateTime ts;bool belongs=DateTime.TryParse(Str(data,"ts"),out ts) && ts.ToUniversalTime()>=processStart.ToUniversalTime();
        if(!belongs || !Fresh(data,"ts",now,300))return new ComponentState("Запись",(now-processStart).TotalSeconds<180?"starting":"error",(now-processStart).TotalSeconds<180?"Запись запускается":"Нет свежего состояния","Проверяем каждый двухминутный фрагмент");
        if(Str(data,"schema_version")=="2") {
            if(Str(data,"storage_error")!="" || Number(data,"pending_memory_bytes")>0)
                return new ComponentState("Запись","error","Ошибка сохранения записи","Захваченный звук ожидает записи на диск");
            if(!Fresh(data,"last_checkpoint",now,15))
                return new ComponentState("Запись","error","Нет свежего сохранения","Проверяем запись на диск");
            if(Str(data,"mic_state")!="ok" || Str(data,"loopback_state")!="ok")
                return new ComponentState("Запись","warning","Восстанавливаем звук","Микрофон: "+(Str(data,"mic_state")=="ok"?"работает":"ожидание")+" · система: "+(Str(data,"loopback_state")=="ok"?"работает":"ожидание"));
            if(Number(data,"disk_free_gb")<10)
                return new ComponentState("Запись","warning","Мало места для записей","Свободно "+Str(data,"disk_free_gb")+" ГБ · архив не удаляется");
            if(Number(data,"pending_journals")>0)
                return new ComponentState("Запись","warning","Досохраняем фрагменты","Звук сохранён локально · повторяем сборку WAV");
            return new ComponentState("Запись","healthy","Запись и сохранение работают","Микрофон + системный звук · "+ts.ToLocalTime().ToString("HH:mm"));
        }
        double mic,sys;double.TryParse(Str(data,"mic_sec"),out mic);double.TryParse(Str(data,"sys_sec"),out sys);
        if(Str(data,"loopback_state")!="ok" || Str(data,"mic_device")=="" || mic<1 || sys<1)return new ComponentState("Запись","warning","Нужна проверка звука","Микрофон или системный звук недоступен");
        return new ComponentState("Запись","healthy","Запись работает","Микрофон + системный звук · "+ts.ToLocalTime().ToString("HH:mm"));
    }
    static double Number(Dictionary<string,object> data,string key){object value;if(!data.TryGetValue(key,out value)||value==null)return 0;try{return Convert.ToDouble(value,System.Globalization.CultureInfo.InvariantCulture);}catch{return 0;}}
    internal static ComponentState WithDoctor(ComponentState audio,Dictionary<string,object> doctor,DateTime now){
        // Capture errors always take precedence over remote STT information.
        if(audio.state!="healthy")return audio;
        // Optional: a status file written by whatever processes the uploads (e.g. speech-to-text).
        // No file means no remote processing is configured.
        if(doctor==null)return audio;
        if(Str(doctor,"schema_version")!="1" || !Fresh(doctor,"updated_at",now,300))
            return new ComponentState("Запись","warning","Нет свежего статуса распознавания","Запись работает · проверяем связь с сервером");
        string state=Str(doctor,"state");
        if(state=="investigate")return new ComponentState("Запись","warning","Распознавание требует проверки","Запись работает · автоматическое восстановление не помогло");
        if(state=="repairing")return new ComponentState("Запись","repairing","Восстанавливаем распознавание","Запись работает · сервер повторно обрабатывает фрагмент");
        if(state!="healthy")return new ComponentState("Запись","warning","Неизвестен статус распознавания","Запись работает · проверяем сервер");
        return audio;
    }
    ComponentState Audio(){
        var settings=HubSettings.Current;
        bool manageRecorder=manage && settings.ManageRecorder;
        bool running=false;DateTime oldest=DateTime.MaxValue;
        // The venv launcher and its Python child are one recorder, not two instances.
        using(var query=new ManagementObjectSearcher("SELECT ProcessId, CommandLine FROM Win32_Process WHERE Name='pythonw.exe' OR Name='python.exe'")){
            foreach(ManagementObject item in query.Get())using(item){
                string command=(string)item["CommandLine"]??"";
                if(command.Length==0 || !ChromeLauncher.Split(command).Skip(1).Any(arg =>
                    String.Equals(arg,settings.RecorderPath,StringComparison.OrdinalIgnoreCase) ||
                    false))continue;
                running=true;
                try{using(var p=Process.GetProcessById(Convert.ToInt32(item["ProcessId"])))if(p.StartTime<oldest)oldest=p.StartTime;}catch(ArgumentException){}
            }
        }
        string paused=Path.Combine(ProxyApp.Root,"control","recorder.paused");
        bool stopRequested=File.Exists(settings.StopFlagPath);
        if(stopRequested && manageRecorder)File.WriteAllText(paused,DateTime.Now.ToString("o"));
        if(stopRequested || (settings.ManageRecorder && File.Exists(paused)))
            return new ComponentState("Запись","paused",running?"Остановка записи":"Запись приостановлена",
                settings.ManageRecorder?"Возобновление через меню центра":"Запись управляется внешней задачей");
        if(!running && manageRecorder && DateTime.Now>=nextStart){
            if(!File.Exists(settings.PythonPath)||!File.Exists(settings.RecorderPath))return new ComponentState("Запись","error","Не найден рекордер","Проверь путь к рекордеру в hub-config.json");
            retries++;nextStart=DateTime.Now.AddSeconds(Math.Min(300,30*Math.Pow(2,Math.Min(retries-1,4))));
            var info=new ProcessStartInfo(settings.PythonPath,"\""+settings.RecorderPath+"\""){UseShellExecute=false,CreateNoWindow=true,WorkingDirectory=Path.GetDirectoryName(settings.RecorderPath)};
            foreach(string key in new[]{"HTTP_PROXY","HTTPS_PROXY","ALL_PROXY","NO_PROXY","CODEX_HOME","ELECTRON_RUN_AS_NODE"})info.EnvironmentVariables.Remove(key);
            if(settings.ExternalProxy){
                info.EnvironmentVariables["RECORDER_LOG_DIR"]=Path.GetDirectoryName(settings.AudioStatusPath);
                info.EnvironmentVariables["RECORDER_STOP_FLAG"]=settings.StopFlagPath;
            }
            using(var p=Process.Start(info)){}
            launched=DateTime.Now;Log("Recorder start requested");
            return new ComponentState("Запись","starting","Запись запускается","Ждём первый двухминутный фрагмент");
        }
        Dictionary<string,object> data=new Dictionary<string,object>();
        try{data=Read(settings.AudioStatusPath);}catch(IOException){}catch(ArgumentException){}
        var result=AudioState(data,running,DateTime.Now,oldest==DateTime.MaxValue?launched:oldest);
        if(result.state=="healthy")retries=0;
        Dictionary<string,object> doctor=null;try{doctor=Read(settings.DoctorStatusPath);}catch(IOException){}catch(ArgumentException){}
        return WithDoctor(result,doctor,DateTime.Now);
    }
    void Run(){do{try{
        var proxy=ReadProxyState(ProxyApp.Root,DateTime.Now);
        if(connection!=null)proxy=connection.Display(proxy);
        ComponentState audio;try{audio=Audio();}catch(Exception e){audio=new ComponentState("Запись","error","Не удалось проверить запись","Подробности в журнале центра");Log(e.Message);}
        var states=new[]{proxy,audio};lock(gate)snapshot=states;
        if(manage){string path=Path.Combine(ProxyApp.Root,"hub-status.json"),tmp=path+".tmp";File.WriteAllText(tmp,new JavaScriptSerializer().Serialize(new{updated=DateTime.Now.ToString("o"),components=states}));if(File.Exists(path))File.Replace(tmp,path,null);else File.Move(tmp,path);}
    }catch(Exception e){Log(e.Message);}}while(!stop.WaitOne(10000));}
    internal static void Log(string message){try{string path=Path.Combine(ProxyApp.Root,"logs","hub.log");if(File.Exists(path)&&new FileInfo(path).Length>1048576){File.Copy(path,path+".1",true);File.WriteAllText(path,"");}File.AppendAllText(path,DateTime.Now.ToString("o")+" "+message+Environment.NewLine);}catch{}}
    public void Dispose(){stop.Set();if(worker!=null)worker.Join(6000);}
}
