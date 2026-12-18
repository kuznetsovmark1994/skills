using System;
using System.IO;
using System.Linq;
using System.Diagnostics;
using System.Threading;
using System.Windows.Forms;
using System.Drawing;
using Microsoft.Win32;

// Tray app: one icon, two status bars (proxy, recorder). No hover popups, no windows at autostart.
static class ProxyApp
{
    internal static readonly string Root=HubSettings.Root;
    [STAThread] static int Main(string[] args){
        if(args.Length==2 && args[0]=="--export-art"){HubArt.Export(args[1]);return 0;}
        bool preview=args.Contains("--preview"),show=args.Contains("--show");
        if(File.Exists(Path.Combine(Root,"control","quit"))&&!preview){if(!show)return 0;File.Delete(Path.Combine(Root,"control","quit"));}
        using(var mutex=new Mutex(false,preview?"Local\\BrainHub.Preview":"Local\\BrainHub.NativeApp")){
            bool held=false;
            try{try{held=mutex.WaitOne(0);}catch(AbandonedMutexException){held=true;}
                if(!held){if(show)using(var evt=EventWaitHandle.OpenExisting("Local\\BrainHub.Show"))evt.Set();return 0;}
                Application.SetUnhandledExceptionMode(UnhandledExceptionMode.ThrowException);Application.EnableVisualStyles();Application.SetCompatibleTextRenderingDefault(false);
                using(var app=new ProxyContext(preview,show||preview))Application.Run(app);return 0;
            }catch(Exception e){HubComponents.Log(e.ToString());return 1;}finally{if(held)mutex.ReleaseMutex();}
        }
    }
}
sealed class ProxyContext : ApplicationContext
{
    const int Rows=2;
    readonly ProxyEngine engine;
    readonly HubComponents components;
    readonly ConnectionMonitor connection;
    readonly NotifyIcon tray=new NotifyIcon();
    readonly System.Windows.Forms.Timer timer=new System.Windows.Forms.Timer();
    readonly EventWaitHandle showEvent;
    readonly HubPanel panel;
    readonly ContextMenuStrip menu=new ContextMenuStrip();
    readonly ToolStripLabel[] statusRows=new ToolStripLabel[Rows];
    readonly bool preview;
    readonly HubSettings settings;
    Icon icon;string iconKey="", viewKey="";bool closed;
    public ProxyContext(bool isPreview,bool show){
        preview=isPreview;settings=HubSettings.Current;connection=preview?null:new ConnectionMonitor(ProxyApp.Root);
        components=new HubComponents(!preview,connection);
        panel=new HubPanel(()=>Open("--chrome"));
        menu.Font=new Font("Segoe UI",10);menu.ShowImageMargin=true;
        for(int i=0;i<Rows;i++){statusRows[i]=new ToolStripLabel("Проверяем…");menu.Items.Add(statusRows[i]);}
        menu.Items.Add(new ToolStripSeparator());
        menu.Items.Add("Открыть полное окно",null,(s,e)=>{panel.UpdateStates(components.Snapshot());panel.Popup(true);});
        menu.Items.Add("История соединения по часам",null,(s,e)=>OpenConnectionHistory());
        menu.Items.Add(new ToolStripSeparator());
        var actions=new ToolStripMenuItem("Управление");menu.Items.Add(actions);
        actions.DropDownItems.Add("Открыть Chrome через прокси",null,(s,e)=>Open("--chrome"));
        if(!settings.ExternalProxy)actions.DropDownItems.Add("Возобновить прокси",null,(s,e)=>{if(engine!=null)engine.Resume();});
        if(settings.ManageRecorder)actions.DropDownItems.Add("Возобновить запись",null,(s,e)=>{string p=Path.Combine(ProxyApp.Root,"control","recorder.paused");if(File.Exists(p))File.Delete(p);});
        actions.DropDownItems.Add("Открыть журналы",null,(s,e)=>Process.Start("explorer.exe","\""+Path.Combine(ProxyApp.Root,"logs")+"\""));
        actions.DropDownItems.Add(new ToolStripSeparator());actions.DropDownItems.Add("Завершить центр…",null,(s,e)=>Quit());
        tray.ContextMenuStrip=menu;tray.Text="";icon=HubArt.Icon(HubComponents.Initial());tray.Icon=icon;tray.Visible=!preview;
        tray.MouseClick+=(s,e)=>{if(e.Button==MouseButtons.Left){UpdateStatus();menu.Show(Cursor.Position,ToolStripDropDownDirection.AboveLeft);}};
        if(!preview){showEvent=new EventWaitHandle(false,EventResetMode.AutoReset,"Local\\BrainHub.Show");engine=new ProxyEngine(settings,connection.RecordIncident);engine.Start();connection.Start();SystemEvents.PowerModeChanged+=PowerChanged;SystemEvents.SessionEnding+=SessionEnding;}
        components.Start();timer.Interval=1000;timer.Tick+=(s,e)=>UpdateStatus();timer.Start();if(show)panel.Popup(true);
    }
    void OpenConnectionHistory(){
        string path=Path.Combine(ProxyApp.Root,"logs",ConnectionMonitor.ReportName);
        if(File.Exists(path))Process.Start("notepad.exe","\""+path+"\"");
        else MessageBox.Show("История появится после первого замера.","Brain Hub",MessageBoxButtons.OK,MessageBoxIcon.Information);
    }
    // Chrome pinned to the local proxy (see ChromeLauncher.cs). The original setup ran this from a
    // separate launcher exe; in-process is enough for a starting point.
    void Open(string args){try{ChromeLauncher.Open(true,"",()=>{if(engine!=null)engine.Resume();});}catch(Exception e){MessageBox.Show(e.Message,"Brain Hub",MessageBoxButtons.OK,MessageBoxIcon.Warning);}}
    void Quit(){if(preview){ExitThread();return;}
        string message=settings.ExternalProxy?"Остановится проверка статусов. Завершить центр?":
            "Прокси отключится. Запись продолжит текущий фрагмент. Завершить центр?";
        if(MessageBox.Show(message,"Brain Hub",MessageBoxButtons.YesNo,MessageBoxIcon.Question)!=DialogResult.Yes)return;
        File.WriteAllText(Path.Combine(ProxyApp.Root,"control","quit"),DateTime.Now.ToString("o"));ExitThread();}
    void PowerChanged(object s,PowerModeChangedEventArgs e){engine.RefreshNetwork();}
    void SessionEnding(object s,SessionEndingEventArgs e){engine.Stop();}
    void UpdateStatus(){
        var states=components.Snapshot();
        if(engine!=null){
            string alert=engine.TakeAlert();
            if(alert!=null){
                tray.ShowBalloonTip(10000,"Brain Hub · сбой прокси",alert+". Brain Hub проверяет восстановление.",ToolTipIcon.Error);
                HubComponents.Log("Proxy outage notification requested");
            }
        }
        if(showEvent!=null&&showEvent.WaitOne(0)){panel.UpdateStates(states);panel.Popup(true);}
        string details=String.Join("|",states.Select(s=>s.name+":"+s.state+":"+s.title+":"+s.detail));
        if(details!=viewKey){
            for(int i=0;i<Rows;i++){
                statusRows[i].Text=states[i].name+" — "+states[i].title;
                var old=statusRows[i].Image;statusRows[i].Image=Dot(states[i].state);if(old!=null)old.Dispose();
            }
            if(panel.Visible)panel.UpdateStates(states);viewKey=details;
        }
        string key=String.Join("|",states.Select(s=>s.state));if(key!=iconKey){var next=HubArt.Icon(states);tray.Icon=next;panel.Icon=next;if(icon!=null)icon.Dispose();icon=next;iconKey=key;}
    }
    static Bitmap Dot(string state){
        var dot=new Bitmap(16,16);
        using(var g=Graphics.FromImage(dot))using(var b=new SolidBrush(HubArt.StateColor(state))){g.SmoothingMode=System.Drawing.Drawing2D.SmoothingMode.AntiAlias;g.FillEllipse(b,4,4,8,8);}
        return dot;
    }
    protected override void ExitThreadCore(){Close();base.ExitThreadCore();}
    void Close(){if(closed)return;closed=true;timer.Stop();components.Dispose();if(!preview){SystemEvents.PowerModeChanged-=PowerChanged;SystemEvents.SessionEnding-=SessionEnding;engine.Stop();connection.Dispose();showEvent.Dispose();}tray.Visible=false;tray.Dispose();panel.Dispose();foreach(var row in statusRows)if(row.Image!=null)row.Image.Dispose();menu.Dispose();if(icon!=null)icon.Dispose();timer.Dispose();}
    protected override void Dispose(bool disposing){if(disposing)Close();base.Dispose(disposing);}
}
