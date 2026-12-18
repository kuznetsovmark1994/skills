using System;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Text.RegularExpressions;
using System.Web.Script.Serialization;

sealed class HubSettings
{
    // Expected public IPv4 of your proxy exit; real value comes from hub-config.json.
    internal const string LegacyExitIp = "203.0.113.10";
    internal static readonly string Root = Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "BrainHub");
    static readonly Lazy<HubSettings> current = new Lazy<HubSettings>(() => Load(Root));

    public HubSettings() { }
    public int ProxyPort { get; set; }
    public string ProxyExitIp { get; set; }
    public string[] FallbackProxyExitIps { get; set; }
    public string FallbackSshHost { get; set; }
    public int FallbackSocksPort { get; set; }
    public bool UseAntigravityUnlocker { get; set; }
    public string RecorderPath { get; set; }
    public string PythonPath { get; set; }
    public string AudioStatusPath { get; set; }
    public string DoctorStatusPath { get; set; }
    public string StopFlagPath { get; set; }
    public bool ManageRecorder { get; set; }
    internal bool ExternalProxy { get; private set; }
    internal string ProxyUrl { get { return "http://127.0.0.1:" + ProxyPort; } }
    internal static HubSettings Current { get { return current.Value; } }

    internal bool IsFallbackExit(string address)
    {
        return FallbackProxyExitIps != null && FallbackProxyExitIps.Contains(address);
    }

    internal bool AcceptsExit(string address)
    {
        return address == ProxyExitIp || IsFallbackExit(address);
    }

    internal static HubSettings Load(string root)
    {
        string path = Path.Combine(root, "hub-config.json");
        if (!File.Exists(path)) return new HubSettings {
            ProxyPort = 18080, ProxyExitIp = LegacyExitIp,
            RecorderPath = @"C:\brain-hub\recorder\recorder.py",
            PythonPath = @"C:\brain-hub\venv\Scripts\pythonw.exe",
            AudioStatusPath = @"C:\brain-hub\logs\status.json",
            DoctorStatusPath = @"C:\brain-hub\doctor\status.json",
            StopFlagPath = @"C:\brain-hub\stop.flag", ManageRecorder = true
        };

        var settings = new JavaScriptSerializer().Deserialize<HubSettings>(File.ReadAllText(path));
        IPAddress expected;
        if (settings == null || settings.ProxyPort < 1 || settings.ProxyPort > 65535 ||
            !IPAddress.TryParse(settings.ProxyExitIp, out expected) ||
            expected.AddressFamily != AddressFamily.InterNetwork || expected.ToString() != settings.ProxyExitIp)
            throw new InvalidDataException("Укажи корректный порт и ожидаемый IPv4 в hub-config.json.");
        if (settings.FallbackProxyExitIps != null && settings.FallbackProxyExitIps.Any(address => !IsCanonicalIp(address)))
            throw new InvalidDataException("Укажи корректные IP-адреса резервного прокси в hub-config.json.");
        if (!String.IsNullOrEmpty(settings.FallbackSshHost) &&
            (!Regex.IsMatch(settings.FallbackSshHost, @"\A[A-Za-z0-9][A-Za-z0-9._-]*\z") ||
             settings.FallbackSocksPort < 1 || settings.FallbackSocksPort > 65535 ||
             settings.FallbackSocksPort == settings.ProxyPort ||
             settings.FallbackProxyExitIps == null || settings.FallbackProxyExitIps.Length == 0))
            throw new InvalidDataException("Укажи SSH-алиас, отдельный SOCKS-порт и адреса резервного прокси в hub-config.json.");
        settings.RecorderPath = FullPath(settings.RecorderPath, "RecorderPath");
        settings.PythonPath = FullPath(settings.PythonPath, "PythonPath");
        settings.AudioStatusPath = FullPath(settings.AudioStatusPath, "AudioStatusPath");
        settings.DoctorStatusPath = FullPath(settings.DoctorStatusPath, "DoctorStatusPath");
        settings.StopFlagPath = FullPath(settings.StopFlagPath, "StopFlagPath");
        settings.ExternalProxy = true;
        return settings;
    }

    static bool IsCanonicalIp(string value)
    {
        IPAddress address;
        return IPAddress.TryParse(value, out address) && address.ToString() == value;
    }

    static string FullPath(string path, string field)
    {
        if (String.IsNullOrWhiteSpace(path) || !Path.IsPathRooted(path) || Path.GetPathRoot(path).Length < 3)
            throw new InvalidDataException("Укажи абсолютный путь в hub-config.json для " + field + ".");
        return Path.GetFullPath(path);
    }
}
