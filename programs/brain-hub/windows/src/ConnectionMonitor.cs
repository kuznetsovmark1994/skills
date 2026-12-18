using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;
using System.Net;
using System.Runtime.InteropServices;

sealed class ConnectionMonitor : IDisposable
{
    internal const string ReportName="connectivity-hourly.csv";
    internal const string ReportHeader="Час начала (местное время);Ожидалось замеров;Прокси OK;Прокси сбой;Прокси пауза;Без данных о прокси;Инциденты прокси;Codex замеры с записями;Codex сетевые ошибки;Chrome проверка OK;Chrome проверка сбой;Chrome проверка без результата;Chrome через прокси не запущен;Франкфурт OK;Франкфурт сбой;Замеры с соединениями мимо прокси;Соединений мимо прокси (сумма);Замеры: Яндекс через прокси";
    const string HourFormat="yyyyMMddHH";
    const int IntervalSeconds=30;
    readonly string root, directory, report;
    readonly object disk=new object();
    readonly ManualResetEvent stop=new ManualResetEvent(false);
    readonly CodexNetworkLog codex=new CodexNetworkLog();
    readonly Dictionary<DateTime,string> completed=new Dictionary<DateTime,string>();
    volatile string appError="", leakTitle="";
    volatile bool storageError;
    DateTime lastCodexError=DateTime.MinValue, nextChrome=DateTime.MinValue;
    string chromeResult="";
    int awsStreak,leakStreak;
    readonly HashSet<string> leaksLogged=new HashSet<string>();
    Thread worker;

    internal ConnectionMonitor(string root)
    {
        this.root=root;
        directory=Path.Combine(root,"logs","connection");
        report=Path.Combine(root,"logs",ReportName);
    }

    internal void Start()
    {
        worker=new Thread(Run){IsBackground=true,Name="Connection history"};
        worker.Start();
    }

    internal void RecordIncident(string reason)
    {
        try { Record(DateTime.UtcNow,"proxy-incident",reason); }
        catch(IOException) { storageError=true; }
        catch(UnauthorizedAccessException) { storageError=true; }
    }

    void Record(DateTime utc,string kind,string code="")
    {
        lock(disk) {
            Directory.CreateDirectory(directory);
            File.AppendAllText(HourPath(utc),utc.ToString("o")+";"+kind+";"+code+Environment.NewLine);
        }
    }

    string HourPath(DateTime hour){return Path.Combine(directory,hour.ToString(HourFormat,CultureInfo.InvariantCulture)+".csv");}

    static DateTime Hour(DateTime value){return value.Date.AddHours(value.Hour);}

    internal static string Summary(DateTime hour, DateTime until, IEnumerable<string> lines)
    {
        var proxySlots=new Dictionary<long,string>();
        int incidents=0,codexRead=0,codexErrors=0,chromeOk=0,chromeFail=0,chromeUnknown=0,chromeClosed=0,awsOk=0,awsDown=0,leakSamples=0,leakTotal=0,yandexProxied=0;
        foreach(string line in lines) {
            var fields=line.Split(';');
            DateTimeOffset time;
            if(fields.Length<2 || !DateTimeOffset.TryParse(fields[0],CultureInfo.InvariantCulture,DateTimeStyles.None,out time))continue;
            DateTime utc=time.UtcDateTime;
            if(utc<hour || utc>=hour.AddHours(1) || utc>until)continue;
            switch(fields[1]) {
                case "proxy-ok":
                case "proxy-down":
                case "proxy-paused":
                    proxySlots[(utc-hour).Ticks/TimeSpan.FromSeconds(IntervalSeconds).Ticks]=fields[1];
                    break;
                case "proxy-incident":incidents++;break;
                case "codex-log":codexRead++;break;
                case "codex-error":codexErrors++;break;
                case "chrome-ok":chromeOk++;break;
                case "chrome-error":chromeFail++;break;
                case "chrome-unknown":chromeUnknown++;break;
                case "chrome-closed":chromeClosed++;break;
                case "aws-ok":awsOk++;break;
                case "aws-down":awsDown++;break;
                case "net-audit": {
                    var audit=NetworkAudit.Parse(fields.Length>2?fields[2]:"");
                    if(audit.Leaks>0){leakSamples++;leakTotal+=audit.Leaks;}
                    if(audit.YandexProxied>0)yandexProxied++;
                    break;
                }
            }
        }
        int expected=Math.Min(120,Math.Max(0,1+(int)Math.Floor((until-hour).TotalSeconds/IntervalSeconds)));
        return hour.ToLocalTime().ToString("yyyy-MM-dd HH:mm zzz",CultureInfo.InvariantCulture)+";"+
            String.Join(";",new[]{expected,proxySlots.Values.Count(v=>v=="proxy-ok"),
                proxySlots.Values.Count(v=>v=="proxy-down"),proxySlots.Values.Count(v=>v=="proxy-paused"),
                Math.Max(0,expected-proxySlots.Count),incidents,codexRead,codexErrors,chromeOk,chromeFail,chromeUnknown,chromeClosed,awsOk,awsDown,leakSamples,leakTotal,yandexProxied});
    }

    void Publish(DateTime now)
    {
        DateTime current=Hour(now), cutoff=current.AddDays(-7).AddHours(1);
        lock(disk) {
            Directory.CreateDirectory(directory);
            DateTime earliest=current;
            foreach(string path in Directory.EnumerateFiles(directory,"*.csv")) {
                DateTime hour;
                if(!DateTime.TryParseExact(Path.GetFileNameWithoutExtension(path),HourFormat,CultureInfo.InvariantCulture,
                    DateTimeStyles.AssumeUniversal|DateTimeStyles.AdjustToUniversal,out hour))continue;
                if(hour<cutoff)File.Delete(path);
                else if(hour<earliest)earliest=hour;
            }
            foreach(var expired in completed.Keys.Where(t=>t<cutoff).ToArray())completed.Remove(expired);
            var lines=new List<string>{ReportHeader};
            for(DateTime hour=current;hour>=earliest;hour=hour.AddHours(-1)) {
                string summary;
                if(hour>=current.AddHours(-1) || !completed.TryGetValue(hour,out summary)) {
                    string path=HourPath(hour);
                    summary=Summary(hour,now,File.Exists(path)?File.ReadLines(path):Enumerable.Empty<string>());
                    if(hour<current.AddHours(-1))completed[hour]=summary;
                }
                lines.Add(summary);
            }
            string temp=report+".tmp";
            File.WriteAllLines(temp,lines,new UTF8Encoding(true));
            if(File.Exists(report))File.Replace(temp,report,null);else File.Move(temp,report);
        }
    }

    internal ComponentState Display(ComponentState proxy)
    {
        string leak=leakTitle;
        if(leak!=""&&(proxy.state=="healthy"||proxy.state=="error"))
            return new ComponentState("Прокси","error",leak,proxy.state=="healthy"?"Прокси работает · см. историю связи":proxy.title);
        if(proxy.state!="healthy")return proxy;
        string error=appError;
        if(error!="")return new ComponentState("Прокси","error",error,"Прокси работает · см. историю связи");
        if(storageError)proxy.detail="Прокси работает · история связи недоступна";
        return proxy;
    }

    void Sample(DateTime now)
    {
        ComponentState proxy=HubComponents.ReadProxyState(root,now);
        Record(now,proxy.state=="healthy"?"proxy-ok":proxy.state=="disabled"?"proxy-paused":
            proxy.state=="error" && proxy.title!="Нет свежего состояния"?"proxy-down":"proxy-unknown");

        var result=codex.Read(now);
        if(result.Observed)Record(now,"codex-log");
        foreach(var item in result.Errors) {
            Record(item.Item1,"codex-error",item.Item2);
            if(item.Item1>lastCodexError)lastCodexError=item.Item1;
        }

        // Every sample: which protected app talks to the network past the proxy, and
        // whether a browser that must stay direct (e.g. a work browser on a corporate VPN) uses a proxy.
        var audit=NetworkAudit.Measure();
        Record(now,"net-audit",audit.Encode());
        if(leaksLogged.Count>512)leaksLogged.Clear();
        foreach(string leak in audit.Samples)
            if(leaksLogged.Add(Hour(now).ToString(HourFormat,CultureInfo.InvariantCulture)+leak))HubComponents.Log("Мимо прокси: "+leak);
        leakStreak=audit.Leaks>0?leakStreak+1:0;
        if(ChromeLauncher.UsesSecondaryProxy) {
            bool aws=NetworkAudit.ProbeExit(ChromeLauncher.ProxyUrl,ChromeLauncher.ExpectedExitIp);
            Record(DateTime.UtcNow,aws?"aws-ok":"aws-down");
            awsStreak=aws?0:awsStreak+1;
        } else awsStreak=0;
        if(now>=nextChrome) {
            nextChrome=now.AddMinutes(2);
            chromeResult=CheckChrome();
            Record(DateTime.UtcNow,"chrome-"+chromeResult);
        }
        leakTitle=leakStreak>=2?audit.LeakTitle:"";
        appError=awsStreak>=2?"Chrome · второй выход прокси не отвечает"
            :now-lastCodexError<TimeSpan.FromMinutes(2)
            ?"ChatGPT · недавняя сетевая ошибка":chromeResult=="error"?"Chrome · сбой контрольной загрузки":"";
        Publish(DateTime.UtcNow);
    }

    string CheckChrome()
    {
        try {
            string exe=ChromeLauncher.ActiveProxyBrowser();
            if(exe==null)return "closed";
            string profile=Path.Combine(root,"chrome-check");
            string args=ChromeLauncher.ProxyArgument+" --disable-quic --force-webrtc-ip-handling-policy=disable_non_proxied_udp"+
                " --headless --disable-background-networking --disable-extensions --disable-sync --no-first-run"+
                " --no-default-browser-check --user-data-dir=\""+profile+"\" --dump-dom https://www.cloudflare.com/cdn-cgi/trace";
            var start=new ProcessStartInfo(exe,args){UseShellExecute=false,CreateNoWindow=true,RedirectStandardOutput=true,RedirectStandardError=true};
            IntPtr job=ProxyEngine.CreateChildJob();
            try {
                using(var process=Process.Start(start)) {
                    if(!ProxyEngine.AssignProcessToJobObject(job,process.Handle)) {
                        if(!process.HasExited)process.Kill();
                        return "unknown";
                    }
                    var output=process.StandardOutput.ReadToEndAsync();
                    var errors=process.StandardError.ReadToEndAsync();
                    var elapsed=Stopwatch.StartNew();
                    while(!process.WaitForExit(250)) {
                        if(stop.WaitOne(0))return "unknown";
                        if(elapsed.Elapsed.TotalSeconds>=15)return "unknown";
                    }
                    if(!output.Wait(500) || !errors.Wait(500))return "unknown";
                    return ChromeOutcome(output.Result,errors.Result,process.ExitCode,ChromeLauncher.ExpectedExitIp,ChromeLauncher.FallbackExitIps);
                }
            } finally { ProxyEngine.CloseHandle(job); }
        } catch(Exception e) {
            HubComponents.Log("Chrome connection check: "+e.GetType().Name);
            return "unknown";
        }
    }

    internal static string ChromeOutcome(string page,string diagnostics,int exitCode,string expectedIp=HubSettings.LegacyExitIp,string[] fallbackIps=null)
    {
        if(exitCode==0 && new[]{expectedIp}.Concat(fallbackIps??Enumerable.Empty<string>()).Any(ip=>
            Regex.IsMatch(page,@"(?:>|[\r\n])ip="+Regex.Escape(ip)+@"(?:<|[\r\n])")))return "ok";
        if(Regex.IsMatch(diagnostics,@"ERR_(?:PROXY_CONNECTION_FAILED|TUNNEL_CONNECTION_FAILED|CONNECTION_REFUSED|CONNECTION_RESET|CONNECTION_TIMED_OUT|NAME_NOT_RESOLVED)") ||
            (exitCode==0 && page.Contains("<html")))return "error";
        return "unknown";
    }

    void Run()
    {
        long slot=-1;
        while(!stop.WaitOne(0)) {
            DateTime now=DateTime.UtcNow;
            long current=now.Ticks/TimeSpan.FromSeconds(IntervalSeconds).Ticks;
            if(current!=slot) {
                slot=current;
                try { Sample(now);storageError=false; }
                catch(Exception e) {
                    if(!storageError)HubComponents.Log("Connection monitor: "+e.GetType().Name);
                    storageError=true;
                }
            }
            if(stop.WaitOne(1000))break;
        }
    }

    public void Dispose()
    {
        stop.Set();
        if(worker==null || worker.Join(3000))stop.Dispose();
    }
}

sealed class CodexNetworkLog
{
    static readonly Regex Error=new Regex(@"\b(?:ERR_(?:PROXY_CONNECTION_FAILED|TUNNEL_CONNECTION_FAILED|NAME_NOT_RESOLVED|CONNECTION_TIMED_OUT|CONNECTION_RESET|CONNECTION_CLOSED|INTERNET_DISCONNECTED|NETWORK_CHANGED|SSL_PROTOCOL_ERROR)|ECONNRESET|ETIMEDOUT)\b|stream disconnected",RegexOptions.IgnoreCase);
    readonly string directory=Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),"Codex","Logs");
    readonly Dictionary<string,long> positions=new Dictionary<string,long>(StringComparer.OrdinalIgnoreCase);
    readonly HashSet<string> recent=new HashSet<string>();
    readonly DateTime started=DateTime.UtcNow;
    const int ReadLimit=262144;

    internal sealed class Result
    {
        internal bool Observed;
        internal readonly List<Tuple<DateTime,string>> Errors=new List<Tuple<DateTime,string>>();
    }

    internal static Tuple<DateTime,string> ParseError(string line)
    {
        int split=line.IndexOf(' ');
        if(split<=0 || split>35 || !(line.IndexOf(" warning [",split,StringComparison.Ordinal)==split ||
            line.IndexOf(" error [",split,StringComparison.Ordinal)==split))return null;
        var match=Error.Match(line,split);
        DateTimeOffset time;
        if(!match.Success || !DateTimeOffset.TryParse(line.Substring(0,split),CultureInfo.InvariantCulture,DateTimeStyles.None,out time))return null;
        return Tuple.Create(time.UtcDateTime,match.Value.ToLowerInvariant().Replace(' ','-'));
    }

    internal Result Read(DateTime now)
    {
        var result=new Result();
        try {
            var files=new[]{now.ToLocalTime().Date.AddDays(-1),now.ToLocalTime().Date}.SelectMany(day=>{
                string folder=Path.Combine(directory,day.ToString(@"yyyy\\MM\\dd",CultureInfo.InvariantCulture));
                return Directory.Exists(folder)?Directory.EnumerateFiles(folder,"codex-desktop*.log"):Enumerable.Empty<string>();
            }).Select(path=>new FileInfo(path)).OrderByDescending(f=>f.LastWriteTimeUtc).Take(8).ToArray();
            foreach(string path in positions.Keys.Where(path=>!files.Any(f=>f.FullName==path)).ToArray())positions.Remove(path);
            if(recent.Count>2048)recent.Clear();
            foreach(var file in files) {
                try {
                    using(var stream=new FileStream(file.FullName,FileMode.Open,FileAccess.Read,FileShare.ReadWrite|FileShare.Delete)) {
                        long position;
                        bool existing=positions.TryGetValue(file.FullName,out position);
                        if(position>stream.Length){position=0;existing=false;}
                        if(!existing)position=Math.Max(0,stream.Length-ReadLimit);
                        stream.Position=position;
                        var bytes=new byte[(int)Math.Min(ReadLimit,stream.Length-position)];
                        int count=stream.Read(bytes,0,bytes.Length);
                        int end=count==0?-1:Array.LastIndexOf(bytes,(byte)'\n',count-1);
                        if(end<0) {
                            positions[file.FullName]=count==ReadLimit?position+count:position;
                            continue;
                        }
                        positions[file.FullName]=position+end+1;
                        string[] lines=Encoding.UTF8.GetString(bytes,0,end).Split('\n');
                        foreach(string line in lines) {
                            int space=line.IndexOf(' ');
                            DateTimeOffset time;
                            if(space<=0 || space>35 || !DateTimeOffset.TryParse(line.Substring(0,space),CultureInfo.InvariantCulture,DateTimeStyles.None,out time)
                                || time.UtcDateTime<started || now-time.UtcDateTime>TimeSpan.FromMinutes(2))continue;
                            result.Observed=true;
                            var error=ParseError(line);
                            if(error!=null && recent.Add(error.Item1.ToString("yyyyMMddHHmmss",CultureInfo.InvariantCulture)+error.Item2))result.Errors.Add(error);
                        }
                    }
                } catch(IOException) {}
            }
        } catch(IOException) {}
        catch(UnauthorizedAccessException) {}
        return result;
    }
}

// Measures, never blocks: established TCP of the apps that must use a local proxy.
// Local connections are fine; anything else from these apps went past the proxy.
static class NetworkAudit
{
    static readonly string[] ProtectedApps={"Claude","ChatGPT","Chrome","Antigravity"};
    static readonly int[] ProxyPorts={18080,18081};
    internal sealed class Result
    {
        internal int Proxied,Leaks,YandexProxied,YandexDirect;
        internal readonly List<string> Samples=new List<string>();
        internal readonly HashSet<string> LeakingApps=new HashSet<string>();
        internal string LeakTitle {get{return "Мимо прокси · "+String.Join(", ",ProtectedApps.Where(LeakingApps.Contains));}}
        internal string Encode(){return "p="+Proxied+",l="+Leaks+",yp="+YandexProxied+",yd="+YandexDirect;}
    }
    internal static Result Parse(string code)
    {
        var r=new Result();
        foreach(string part in code.Split(',')) {
            var kv=part.Split('=');int v;
            if(kv.Length!=2 || !Int32.TryParse(kv[1],out v))continue;
            switch(kv[0]){case "p":r.Proxied=v;break;case "l":r.Leaks=v;break;case "yp":r.YandexProxied=v;break;case "yd":r.YandexDirect=v;break;}
        }
        return r;
    }
    internal static Result Classify(IEnumerable<Tuple<string,IPAddress,int>> connections, int? proxyPort=null,
        bool useAntigravityUnlocker=false)
    {
        var r=new Result();
        foreach(var c in connections) {
            string name=(c.Item1??"").ToLowerInvariant();
            bool local=IPAddress.IsLoopback(c.Item2);
            bool proxy=local && (proxyPort.HasValue?c.Item3==proxyPort.Value:ProxyPorts.Contains(c.Item3));
            if(name=="browser") { if(proxy)r.YandexProxied++; else if(!local)r.YandexDirect++; continue; }
            string app=Array.Find(ProtectedApps,label=>label.Equals(name,StringComparison.OrdinalIgnoreCase));
            if(name=="codex")app="ChatGPT";
            if(app==null)continue;
            if(proxy || (useAntigravityUnlocker && local && app=="Antigravity" && c.Item3==53131))r.Proxied++;
            else if(!local) {
                r.Leaks++;
                r.LeakingApps.Add(app);
                if(r.Samples.Count<10)r.Samples.Add(name+".exe -> "+c.Item2+":"+c.Item3);
            }
        }
        return r;
    }
    internal static Result Measure()
    {
        var names=new Dictionary<int,string>();
        var list=new List<Tuple<string,IPAddress,int>>();
        foreach(var row in Connections()) {
            string name;
            if(!names.TryGetValue(row.Item1,out name)) {
                try{using(var p=Process.GetProcessById(row.Item1))name=p.ProcessName;}
                catch(ArgumentException){name="";}catch(InvalidOperationException){name="";}
                names[row.Item1]=name;
            }
            list.Add(Tuple.Create(name,row.Item2,row.Item3));
        }
        var settings=HubSettings.Current;
        return Classify(list, settings.ExternalProxy?(int?)settings.ProxyPort:null,settings.UseAntigravityUnlocker);
    }
    internal static bool ProbeExit(string proxy,string expectedIp)
    {
        ServicePointManager.SecurityProtocol|=SecurityProtocolType.Tls12;
        try {
            var request=(HttpWebRequest)WebRequest.Create("https://www.cloudflare.com/cdn-cgi/trace");
            request.Proxy=new WebProxy(proxy);request.Timeout=10000;request.ReadWriteTimeout=10000;request.KeepAlive=false;request.UserAgent="BrainHub/1.0";
            using(var response=request.GetResponse()) using(var reader=new StreamReader(response.GetResponseStream()))
                return reader.ReadToEnd().Split('\n').Any(l=>l.Trim()=="ip="+expectedIp);
        } catch(WebException) { return false; }
        catch(IOException) { return false; }
    }
    // Established TCP rows (IPv4 and IPv6) with owning PID; no admin rights needed.
    static List<Tuple<int,IPAddress,int>> Connections()
    {
        var rows=new List<Tuple<int,IPAddress,int>>();
        foreach(int family in new[]{2,23}) {
            int size=0;GetExtendedTcpTable(IntPtr.Zero,ref size,false,family,4,0);
            if(size<=0)continue;
            IntPtr buffer=Marshal.AllocHGlobal(size);
            try {
                if(GetExtendedTcpTable(buffer,ref size,false,family,4,0)!=0)continue;
                int count=Marshal.ReadInt32(buffer);
                int rowSize=family==2?24:56;
                for(int i=0;i<count;i++) {
                    IntPtr row=buffer+4+i*rowSize;
                    int state,port,pid;IPAddress remote;
                    if(family==2) {
                        state=Marshal.ReadInt32(row);
                        remote=new IPAddress(BitConverter.GetBytes(Marshal.ReadInt32(row+12)));
                        port=PortOf(Marshal.ReadInt32(row+16));pid=Marshal.ReadInt32(row+20);
                    } else {
                        var bytes=new byte[16];Marshal.Copy(row+24,bytes,0,16);remote=new IPAddress(bytes);
                        port=PortOf(Marshal.ReadInt32(row+44));state=Marshal.ReadInt32(row+48);pid=Marshal.ReadInt32(row+52);
                    }
                    if(state==5)rows.Add(Tuple.Create(pid,remote,port));   // MIB_TCP_STATE_ESTAB
                }
            } finally { Marshal.FreeHGlobal(buffer); }
        }
        return rows;
    }
    static int PortOf(int raw){return ((raw&0xFF)<<8)|((raw>>8)&0xFF);}
    [DllImport("iphlpapi.dll",SetLastError=true)] static extern uint GetExtendedTcpTable(IntPtr table,ref int size,bool order,int family,int tableClass,uint reserved);
}
