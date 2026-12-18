using System;
using System.IO;
using System.Linq;
using System.Diagnostics;
using System.Management;
using System.Threading;
using System.Runtime.InteropServices;

// One native entry point for Hub buttons, Notion and Chrome shortcuts.
static class ChromeLauncher
{
    internal const string SecondaryProxyUrl = "http://127.0.0.1:18081";
    internal const string SecondaryExitIp = "203.0.113.20" /* second exit for Chrome, set your own */;
    internal static string ProxyUrl
    {
        get { return UsesSecondaryProxy ? SecondaryProxyUrl : HubSettings.Current.ProxyUrl; }
    }
    internal static string ProxyArgument { get { return "--proxy-server=" + ProxyUrl; } }
    internal static string ExpectedExitIp
    {
        get { return UsesSecondaryProxy ? SecondaryExitIp : HubSettings.Current.ProxyExitIp; }
    }
    internal static string[] FallbackExitIps { get { return UsesSecondaryProxy ? null : HubSettings.Current.FallbackProxyExitIps; } }
    internal static bool UsesSecondaryProxy { get { return !HubSettings.Current.ExternalProxy && ManagedProxyUrl() == SecondaryProxyUrl; } }

    static string ManagedProxyUrl()
    {
        var raw = Microsoft.Win32.Registry.GetValue(
            @"HKEY_CURRENT_USER\Software\Policies\Google\Chrome", "ProxySettings", null) as string;
        if (String.IsNullOrEmpty(raw)) return null;
        try {
            var policy = new System.Web.Script.Serialization.JavaScriptSerializer().DeserializeObject(raw)
                as System.Collections.Generic.IDictionary<string, object>;
            object mode, server;
            return policy != null && policy.TryGetValue("ProxyMode", out mode) &&
                policy.TryGetValue("ProxyServer", out server) && (mode as string) == "fixed_servers" ? server as string : null;
        } catch (ArgumentException) { return null; }
        catch (InvalidOperationException) { return null; }
    }
    static readonly string Profile=Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),"Google","Chrome","User Data");
    internal static string ValidateUrl(string value)
    {
        Uri uri;
        if(!Uri.TryCreate(value,UriKind.Absolute,out uri) || uri.Scheme!=Uri.UriSchemeHttps || !String.IsNullOrEmpty(uri.UserInfo) || value.Any(c=>Char.IsControl(c) || c=='"'))
            throw new ArgumentException("Ожидалась безопасная HTTPS-ссылка.");
        return uri.AbsoluteUri;
    }
    internal static string[] Split(string command)
    {
        int count;IntPtr memory=CommandLineToArgvW(command,out count);
        if(memory==IntPtr.Zero)throw new System.ComponentModel.Win32Exception();
        try {var result=new string[count];for(int i=0;i<count;i++)result[i]=Marshal.PtrToStringUni(Marshal.ReadIntPtr(memory,i*IntPtr.Size));return result;}
        finally {LocalFree(memory);}
    }
    internal static bool IsDefaultProfile(string[] args,string profile)
    {
        if(args.Any(a=>a.StartsWith("--type=",StringComparison.OrdinalIgnoreCase)))return false;
        for(int i=0;i<args.Length;i++) {
            string value=null;
            if(args[i].StartsWith("--user-data-dir=",StringComparison.OrdinalIgnoreCase))value=args[i].Substring(16);
            else if(args[i].Equals("--user-data-dir",StringComparison.OrdinalIgnoreCase))value=i+1<args.Length?args[i+1]:"";
            if(value!=null) {try{return Path.GetFullPath(value).TrimEnd('\\').Equals(Path.GetFullPath(profile).TrimEnd('\\'),StringComparison.OrdinalIgnoreCase);}catch{return false;}}
        }
        return true;
    }
    internal static bool CorrectMode(string[] args,bool proxy)
    {
        if(!proxy)return !args.Any(a=>a.StartsWith("--proxy-server") || a.StartsWith("--proxy-pac-url"));
        return args.Contains(ProxyArgument) && args.Contains("--disable-quic") &&
            args.Contains("--force-webrtc-ip-handling-policy=disable_non_proxied_udp") &&
            !args.Contains("--no-proxy-server") && !args.Any(a=>a.StartsWith("--proxy-pac-url"));
    }
    static bool EffectiveMode(string[] args, bool proxy)
    {
        return CorrectMode(args, proxy) || (proxy && ManagedProxyUrl() == ProxyUrl &&
            !args.Any(a => a.StartsWith("--proxy-", StringComparison.OrdinalIgnoreCase) || a == "--no-proxy-server"));
    }

    sealed class Browser {internal int Id;internal string[] Args;}
    static Browser[] Browsers(string exe)
    {
        var found=new System.Collections.Generic.List<Browser>();
        using(var query=new ManagementObjectSearcher("SELECT ProcessId,ExecutablePath,CommandLine FROM Win32_Process WHERE Name='chrome.exe'"))
            foreach(ManagementObject item in query.Get())using(item) {
                string path=item["ExecutablePath"] as string, command=item["CommandLine"] as string;
                if(!String.Equals(path,exe,StringComparison.OrdinalIgnoreCase) || String.IsNullOrEmpty(command))continue;
                var args=Split(command);if(IsDefaultProfile(args,Profile))found.Add(new Browser{Id=Convert.ToInt32(item["ProcessId"]),Args=args});
            }
        return found.ToArray();
    }
    static string FindChrome()
    {
        foreach(var root in new[]{Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles),Environment.GetFolderPath(Environment.SpecialFolder.ProgramFilesX86),Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData)}) {
            string path=Path.Combine(root,"Google","Chrome","Application","chrome.exe");if(File.Exists(path))return path;
        }
        throw new Exception("Google Chrome не найден.");
    }
    internal static string ActiveProxyBrowser()
    {
        var processes=Process.GetProcessesByName("chrome");
        foreach(var process in processes)process.Dispose();
        if(processes.Length==0)return null;
        string exe=FindChrome();
        return Browsers(exe).Any(p=>EffectiveMode(p.Args,true))?exe:null;
    }
    internal static void Open(bool proxy,string url,Action ensureProxy)
    {
        if(url!=null)url=ValidateUrl(url);
        string exe=FindChrome();
        using(var mutex=new Mutex(false,"Local\\BrainHub.ChromeLaunch")) {
            bool held=false;
            try {
                try {held=mutex.WaitOne(60000);}catch(AbandonedMutexException){held=true;}
                if(!held)throw new Exception("Предыдущий запуск Chrome ещё выполняется. Повтори после его завершения.");
                if(proxy)ensureProxy(); // Never touch existing windows while the connection is unavailable.
                var roots=Browsers(exe);
                bool restart=roots.Any(p=>!EffectiveMode(p.Args,proxy));
                if(!restart && roots.Length>0 && url==null) {
                    foreach(var root in roots)try {using(var p=Process.GetProcessById(root.Id)) {
                        if(p.MainWindowHandle!=IntPtr.Zero){ShowWindow(p.MainWindowHandle,9);SetForegroundWindow(p.MainWindowHandle);return;}
                    }}catch(ArgumentException){}
                }
                if(restart) {
                    // Request normal window closure, respecting beforeunload / unsaved forms. Never Kill.
                    foreach(var root in roots)try {using(var p=Process.GetProcessById(root.Id))p.CloseMainWindow();}catch(ArgumentException){}
                    DateTime deadline=DateTime.UtcNow.AddSeconds(20);
                    while(Browsers(exe).Length>0 && DateTime.UtcNow<deadline)Thread.Sleep(250);
                    if(Browsers(exe).Length>0)throw new Exception("Chrome ожидает завершения текущей работы. Сохрани незавершённые формы и закрой Chrome через меню → Выход, затем повтори запуск. Принудительное закрытие отключено.");
                }
                var arguments=proxy?ProxyArgument+" --disable-quic --force-webrtc-ip-handling-policy=disable_non_proxied_udp":"";
                if(roots.Length==0 || restart)arguments+=" --restore-last-session";
                if(url!=null)arguments+=" \""+url+"\"";
                using(var p=Process.Start(new ProcessStartInfo(exe,arguments){UseShellExecute=false,WorkingDirectory=Path.GetDirectoryName(exe)})){}
                DateTime ready=DateTime.UtcNow.AddSeconds(15);
                do {
                    var current=Browsers(exe);
                    if(current.Length>0 && current.All(p=>EffectiveMode(p.Args,proxy)))return;
                    Thread.Sleep(250);
                }while(DateTime.UtcNow<ready);
                throw new Exception("Не удалось подтвердить сетевой режим Chrome. Подробности доступны в журнале Brain Hub.");
            }finally{if(held)mutex.ReleaseMutex();}
        }
    }
    [DllImport("shell32.dll",CharSet=CharSet.Unicode,SetLastError=true)]static extern IntPtr CommandLineToArgvW(string command,out int count);
    [DllImport("kernel32.dll")]static extern IntPtr LocalFree(IntPtr memory);
    [DllImport("user32.dll")]static extern bool ShowWindow(IntPtr window,int command);
    [DllImport("user32.dll")]static extern bool SetForegroundWindow(IntPtr window);
}
