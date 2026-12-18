using System;
using System.IO;
using System.Diagnostics;
using System.Net;
using System.Net.NetworkInformation;

using System.Threading;
using System.Web.Script.Serialization;
using System.Runtime.InteropServices;

sealed class ProxyEngine
{
    static readonly string Root = HubSettings.Root;
    static readonly string Binary = Path.Combine(AppDomain.CurrentDomain.BaseDirectory, "xray.exe");
    static readonly string Paused = Path.Combine(Root, "control", "paused");
    readonly object disk = new object();
    readonly ManualResetEvent stop = new ManualResetEvent(false);
    Thread worker;
    Process child;
    IntPtr job;
    volatile bool refresh = true;
    DateTime lastProbe = DateTime.MinValue, lastRestart = DateTime.MinValue, nextStart = DateTime.MinValue;
    DateTime started, lastSuccess = DateTime.MinValue;
    int failures, crashes, restartDelay = 300;
    string status = "starting", detail = "", exitIp;
    readonly ProxyIncident incident = new ProxyIncident();
    readonly Action<string> reportIncident;
    readonly HubSettings settings;
    readonly FallbackSshTunnel fallback;
    DateTime firstFailure = DateTime.MinValue;
    string pendingAlert;

    internal ProxyEngine(HubSettings settings, Action<string> reportIncident)
    {
        this.settings=settings;
        this.reportIncident=reportIncident;
        if(settings.ExternalProxy && !String.IsNullOrEmpty(settings.FallbackSshHost))
            fallback=new FallbackSshTunnel(settings.FallbackSshHost, settings.FallbackSocksPort);
    }
    internal string TakeAlert() { return Interlocked.Exchange(ref pendingAlert,null); }

    public void Start()
    {
        stop.Reset();
        ServicePointManager.SecurityProtocol = SecurityProtocolType.Tls12;
        NetworkChange.NetworkAddressChanged += NetworkChanged;
        worker = new Thread(Run) { IsBackground=true, Name="Proxy lifecycle" };
        worker.Start();
    }
    public void Stop()
    {

        stop.Set();
        NetworkChange.NetworkAddressChanged -= NetworkChanged;
        if(worker != null && !worker.Join(15000)) { if(job!=IntPtr.Zero) CloseHandle(job); job=IntPtr.Zero; }
    }

    public void Pause() { File.WriteAllText(Paused, DateTime.Now.ToString("o")); refresh=true; }
    public void Resume() { if(File.Exists(Paused)) File.Delete(Paused); refresh=true; }
    public void RefreshNetwork() { refresh=true; }

    void NetworkChanged(object sender, EventArgs args) { refresh=true; }

    void Rotate(string path)
    {
        if(!File.Exists(path) || new FileInfo(path).Length<1048576) return;
        for(int i=3;i>=1;i--) if(File.Exists(path+"."+i)) { if(File.Exists(path+"."+(i+1))) File.Delete(path+"."+(i+1)); File.Move(path+"."+i,path+"."+(i+1)); }
        if(File.Exists(path+".1")) File.Delete(path+".1");
        File.Move(path,path+".1");
    }
    void Log(string name, object data)
    {
        lock(disk) {
            string file=Path.Combine(Root,"logs","service.jsonl"); Rotate(file);
            File.AppendAllText(file,new JavaScriptSerializer().Serialize(new {time=DateTime.Now.ToString("o"),eventName=name,data=data})+Environment.NewLine);
        }
    }
    void ChildLog(string stream, string line)
    {
        if(String.IsNullOrEmpty(line)) return;
        try { lock(disk) { string p=Path.Combine(Root,"logs","xray.log"); Rotate(p); File.AppendAllText(p,DateTime.Now.ToString("o")+" "+stream+" "+line+Environment.NewLine); } } catch { }
    }
    void SetStatus(string value,string text)
    {
        if(status!=value || detail!=text) Log("status",new{status=value,detail=text});
        status=value;detail=text;
        if(incident.Observe(value)) {
            Interlocked.Exchange(ref pendingAlert,text);
            reportIncident(value);
        }
    }
    void Save()
    {
        lock(disk) {
            string path=Path.Combine(Root,"status.json"), temp=path+".tmp";
            File.WriteAllText(temp,new JavaScriptSerializer().Serialize(new {updated=DateTime.Now.ToString("o"),status=status,detail=detail,appPid=Process.GetCurrentProcess().Id,xrayPid=child==null?0:child.Id,proxyPort=settings.ProxyPort,lastSuccess=lastSuccess==DateTime.MinValue?null:lastSuccess.ToString("o"),exitIp=exitIp,failures=failures}));
            if(File.Exists(path)) File.Replace(temp,path,null); else File.Move(temp,path);
        }
    }
    bool WifiReady()
    {
        foreach(NetworkInterface adapter in NetworkInterface.GetAllNetworkInterfaces())
            if(adapter.Name=="Беспроводная сеть" && adapter.OperationalStatus==OperationalStatus.Up) return true;
        return false;
    }
    void StartChild()
    {
        foreach(Process other in Process.GetProcessesByName("xray")) {
            try { if(other.MainModule.FileName.Equals(Binary,StringComparison.OrdinalIgnoreCase)) { other.Kill(); other.WaitForExit(5000); Log("stale-owned-child-cleaned",new{pid=other.Id}); } }
            catch(System.ComponentModel.Win32Exception) { /* A different account's Xray is not ours to manage. */ }
            finally { other.Dispose(); }
        }
        if(job!=IntPtr.Zero) { CloseHandle(job);job=IntPtr.Zero; }
        job=CreateChildJob();
        var info=new ProcessStartInfo(Binary,"run -config \""+Path.Combine(Root,"config","client.json")+"\"") { UseShellExecute=false,CreateNoWindow=true,WorkingDirectory=AppDomain.CurrentDomain.BaseDirectory,RedirectStandardOutput=true,RedirectStandardError=true };
        var process=new Process {StartInfo=info};
        process.OutputDataReceived+=(s,e)=>ChildLog("stdout",e.Data); process.ErrorDataReceived+=(s,e)=>ChildLog("stderr",e.Data);
        try {
            if(!process.Start())throw new InvalidOperationException("Xray did not create a process");
        } catch { process.Dispose();throw; }
        child=process;started=DateTime.UtcNow;
        if(!AssignProcessToJobObject(job,child.Handle)) { child.Kill(); throw new System.ComponentModel.Win32Exception(); }
        child.BeginOutputReadLine(); child.BeginErrorReadLine();
        Log("xray-started",new{pid=child.Id}); lastProbe=DateTime.MinValue;firstFailure=DateTime.MinValue;
    }
    void StopChild(string reason)
    {
        try { if(child!=null && !child.HasExited) { Log("xray-stop-request",new{pid=child.Id,reason=reason}); child.Kill(); child.WaitForExit(5000); } }
        finally {
            if(child!=null) { child.Dispose();child=null; }
            if(job!=IntPtr.Zero) { CloseHandle(job);job=IntPtr.Zero; }
        }
    }
    string ReadExitIp(string address, bool trace)
    {
        try {
            var request=(HttpWebRequest)WebRequest.Create(address);
            request.Proxy=new WebProxy(settings.ProxyUrl);
            request.Timeout=6000;request.ReadWriteTimeout=3000;request.KeepAlive=false;
            request.AllowAutoRedirect=false;request.UserAgent="BrainHub/1.0";
            using(var response=(HttpWebResponse)request.GetResponse()) using(var reader=new StreamReader(response.GetResponseStream())) {
                if(response.StatusCode!=HttpStatusCode.OK)return null;
                var buffer=new char[2048];
                string body=new string(buffer,0,reader.ReadBlock(buffer,0,buffer.Length));
                foreach(string line in body.Split('\n')) {
                    string value=trace && line.StartsWith("ip=")?line.Substring(3).Trim():line.Trim();
                    IPAddress ip;
                    if((!trace || line.StartsWith("ip=")) && IPAddress.TryParse(value,out ip))return ip.ToString();
                }
            }
        } catch(WebException error) { Log("https-failed",new{target=trace?"cloudflare":"ipify",reason=error.Status.ToString()}); }
        catch(IOException) { Log("https-failed",new{target=trace?"cloudflare":"ipify",reason="read-failed"}); }
        return null;
    }
    bool Probe()
    {
        exitIp=ReadExitIp("https://www.cloudflare.com/cdn-cgi/trace",true)
            ?? ReadExitIp("https://api.ipify.org/",false);
        return settings.AcceptsExit(exitIp);
    }
    void Run()
    {
        try {
            Log("app-started",new{pid=Process.GetCurrentProcess().Id,version="1.0"});
            var startup=Stopwatch.StartNew();
            DateTime tick=DateTime.UtcNow;
            while(!stop.WaitOne(0)) {
                DateTime now=DateTime.UtcNow;
                if(fallback!=null)fallback.EnsureRunning(now);
                if(refresh || (now-tick).TotalSeconds>45) { refresh=false;lastProbe=DateTime.MinValue;failures=0;Log("network-or-power-refresh",null); }
                tick=now;
                if(!settings.ExternalProxy && File.Exists(Paused)) { StopChild("manual-pause");SetStatus("paused","Отключён вручную");Save();stop.WaitOne(5000);continue; }
                if(child!=null && child.HasExited) {
                    Log("xray-exited",new{pid=child.Id,exitCode=child.ExitCode}); child.Dispose();child=null;
                    SetStatus("recovering","Восстанавливается соединение");
                    crashes++; nextStart=now.AddSeconds((now-started).TotalSeconds<60?Math.Min(120,5*Math.Pow(2,Math.Min(5,crashes-1))):0);
                }
                if(!settings.ExternalProxy && !WifiReady()) {
                    SetStatus(startup.Elapsed.TotalSeconds<15?"starting":"waiting-for-wifi","Ожидание Wi-Fi");
                    lastProbe=DateTime.MinValue;Save();stop.WaitOne(5000);continue;
                }
                if(!settings.ExternalProxy && child==null && now>=nextStart) {
                    try { StartChild();SetStatus("checking","Проверка соединения"); }
                    catch(Exception error) { StopChild("failed-start");Log("start-failed",new{error=error.Message});nextStart=now.AddSeconds(30);SetStatus("recovering","Повторный запуск через 30 секунд"); }
                }
                if((settings.ExternalProxy || child!=null) && (now-lastProbe).TotalSeconds>=(failures==0?30:5)) {
                    bool ok=Probe();lastProbe=DateTime.UtcNow;
                    if(ok) { lastSuccess=lastProbe;failures=0;firstFailure=DateTime.MinValue;crashes=0;restartDelay=300;SetStatus("healthy","Прокси работает"); }
                    else {
                        failures++;
                        if(firstFailure==DateTime.MinValue)firstFailure=lastProbe;
                        SetStatus(exitIp==null?"upstream-unavailable":"unexpected-exit",exitIp==null?"Нет HTTPS через локальный прокси":"Прокси вышел с неожиданного IP");
                        if(child!=null && exitIp==null && failures>=3 && (lastProbe-firstFailure).TotalSeconds>=120 && (lastProbe-lastRestart).TotalSeconds>=restartDelay) {
                            StopChild("repeated-https-failures");lastRestart=lastProbe;nextStart=lastProbe.AddSeconds(5);
                            restartDelay=Math.Min(900,restartDelay*2);failures=0;
                        }
                    }
                }
                Save();stop.WaitOne(5000);
            }
            StopChild("app-stop");SetStatus("stopped","Фоновое приложение остановлено");Save();Log("app-stopped",null);
        } catch(Exception error) { try { Log("fatal",new{error=error.ToString()}); } catch{} Environment.Exit(1); }
        finally {
            if(fallback!=null)fallback.Dispose();
            if(job!=IntPtr.Zero)CloseHandle(job);
            job=IntPtr.Zero;
        }
    }
    internal static IntPtr CreateChildJob()
    {
        IntPtr handle=CreateJobObject(IntPtr.Zero,null);
        if(handle==IntPtr.Zero)throw new System.ComponentModel.Win32Exception();
        var limits=new ExtendedLimit();limits.Basic.LimitFlags=0x2000;
        int size=Marshal.SizeOf(limits);IntPtr memory=Marshal.AllocHGlobal(size);
        try {
            Marshal.StructureToPtr(limits,memory,false);
            if(!SetInformationJobObject(handle,9,memory,(uint)size))throw new System.ComponentModel.Win32Exception();
            return handle;
        } catch { CloseHandle(handle);throw; }
        finally { Marshal.FreeHGlobal(memory); }
    }
    [StructLayout(LayoutKind.Sequential)] struct BasicLimit { public long PerProcess,PerJob;public uint LimitFlags;public UIntPtr Min,Max;public uint Active;public UIntPtr Affinity;public uint Priority,Scheduling; }
    [StructLayout(LayoutKind.Sequential)] struct IoCounters { public ulong A,B,C,D,E,F; }
    [StructLayout(LayoutKind.Sequential)] struct ExtendedLimit { public BasicLimit Basic;public IoCounters Io;public UIntPtr ProcessMemory,JobMemory,PeakProcess,PeakJob; }
    [DllImport("kernel32.dll",SetLastError=true,CharSet=CharSet.Unicode)] static extern IntPtr CreateJobObject(IntPtr attrs,string name);
    [DllImport("kernel32.dll",SetLastError=true)] static extern bool SetInformationJobObject(IntPtr job,int cls,IntPtr info,uint length);
    [DllImport("kernel32.dll",SetLastError=true)] internal static extern bool AssignProcessToJobObject(IntPtr job,IntPtr process);
    [DllImport("kernel32.dll")] internal static extern bool CloseHandle(IntPtr handle);
}

sealed class FallbackSshTunnel : IDisposable
{
    readonly string host;
    readonly int port;
    Process process;
    IntPtr job;
    DateTime nextAttempt;

    internal FallbackSshTunnel(string host, int port) { this.host=host;this.port=port; }

    internal void EnsureRunning(DateTime now)
    {
        if((process!=null && !process.HasExited) || now<nextAttempt)return;
        Dispose();
        nextAttempt=now.AddSeconds(15);
        string ssh=Path.Combine(Environment.SystemDirectory,"OpenSSH","ssh.exe");
        string config=Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), @".ssh\config");
        string args="-F \""+config+"\" -N -T -D 127.0.0.1:"+port+" -o BatchMode=yes -o StrictHostKeyChecking=yes"+
            " -o ExitOnForwardFailure=yes -o ConnectTimeout=8 -o ServerAliveInterval=20 -o ServerAliveCountMax=2 "+host;
        try {
            job=ProxyEngine.CreateChildJob();
            process=Process.Start(new ProcessStartInfo(ssh,args) {UseShellExecute=false,CreateNoWindow=true});
            if(!ProxyEngine.AssignProcessToJobObject(job,process.Handle)) {
                var error=new System.ComponentModel.Win32Exception();
                if(!process.HasExited)process.Kill();
                throw error;
            }
        } catch(System.ComponentModel.Win32Exception error) {
            Dispose();
            HubComponents.Log("Резервный SSH-туннель · ошибка запуска "+error.NativeErrorCode);
        }
    }

    public void Dispose()
    {
        if(job!=IntPtr.Zero)ProxyEngine.CloseHandle(job);
        job=IntPtr.Zero;
        if(process!=null)process.Dispose();
        process=null;
    }
}

sealed class ProxyIncident
{
    bool open;
    internal static bool IsFailure(string status) {
        return status=="recovering" || status=="waiting-for-wifi" || status=="upstream-unavailable" || status=="unexpected-exit";
    }
    internal bool Observe(string status) {
        if(status=="healthy" || status=="paused")open=false;
        if(open || !IsFailure(status))return false;
        open=true;
        return true;
    }
}
