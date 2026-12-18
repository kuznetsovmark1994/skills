using System;
using System.IO;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Drawing.Imaging;
using System.Runtime.InteropServices;
using System.Windows.Forms;

static class HubArt
{
    internal static readonly Color Green=Color.FromArgb(91,218,159), Amber=Color.FromArgb(246,194,91), Red=Color.FromArgb(255,119,128), Muted=Color.FromArgb(130,143,164);
    internal static Color StateColor(string state){return state=="healthy"?Green:state=="disabled"?Muted:state=="error"?Red:state=="repairing"?Color.FromArgb(78,155,220):Amber;}
    internal static GraphicsPath Round(RectangleF r,float radius){var p=new GraphicsPath();float d=radius*2;p.AddArc(r.X,r.Y,d,d,180,90);p.AddArc(r.Right-d,r.Y,d,d,270,90);p.AddArc(r.Right-d,r.Bottom-d,d,d,0,90);p.AddArc(r.X,r.Bottom-d,d,d,90,90);p.CloseFigure();return p;}
    internal static Bitmap Bitmap(int size,ComponentState[] states){
        var b=new Bitmap(size,size,PixelFormat.Format32bppArgb);using(var g=Graphics.FromImage(b)){
            g.SmoothingMode=SmoothingMode.AntiAlias;g.ScaleTransform(size/64f,size/64f);
            using(var p=Round(new RectangleF(1,1,62,62),17))using(var fill=new SolidBrush(Color.FromArgb(24,32,46)))g.FillPath(fill,p);
            for(int i=0;i<states.Length;i++){float h=30,y=(64-h)/2;using(var p=Round(new RectangleF(18+i*18,y,10,h),5))using(var fill=new SolidBrush(StateColor(states[i].state)))g.FillPath(fill,p);}
        }return b;
    }
    internal static Icon Icon(ComponentState[] states){using(var b=Bitmap(32,states)){IntPtr h=b.GetHicon();try{return (Icon)System.Drawing.Icon.FromHandle(h).Clone();}finally{DestroyIcon(h);}}}
    internal static void Export(string folder){
        Directory.CreateDirectory(folder);var s=HubComponents.Initial();s[0].state=s[1].state="healthy";
        using(var b=Bitmap(256,s))b.Save(Path.Combine(folder,"BrainHub.png"),ImageFormat.Png);
        int[] sizes={16,24,32,48,64,256};var frames=new byte[sizes.Length][];
        for(int i=0;i<sizes.Length;i++)using(var b=Bitmap(sizes[i],s))using(var ms=new MemoryStream()){b.Save(ms,ImageFormat.Png);frames[i]=ms.ToArray();}
        using(var w=new BinaryWriter(File.Create(Path.Combine(folder,"BrainHub.ico")))){w.Write((ushort)0);w.Write((ushort)1);w.Write((ushort)sizes.Length);int offset=6+16*sizes.Length;for(int i=0;i<sizes.Length;i++){w.Write((byte)(sizes[i]==256?0:sizes[i]));w.Write((byte)(sizes[i]==256?0:sizes[i]));w.Write((byte)0);w.Write((byte)0);w.Write((ushort)1);w.Write((ushort)32);w.Write(frames[i].Length);w.Write(offset);offset+=frames[i].Length;}foreach(var f in frames)w.Write(f);}
    }
    [DllImport("user32.dll")]static extern bool DestroyIcon(IntPtr h);
}
sealed class HubPanel : Form
{
    const int Rows=2;
    ComponentState[] states=HubComponents.Initial();
    readonly Label summary=new Label();
    readonly Label[] titles=new Label[Rows],details=new Label[Rows];
    readonly Panel[] cards=new Panel[Rows];
    internal bool Pinned;
    internal DateTime LastHover=DateTime.MinValue;
    protected override bool ShowWithoutActivation {get{return !Pinned;}}
    public HubPanel(Action openChrome){
        Text="Brain Hub";StartPosition=FormStartPosition.Manual;FormBorderStyle=FormBorderStyle.None;ShowInTaskbar=false;TopMost=true;AutoScaleMode=AutoScaleMode.Dpi;
        ClientSize=new Size(480,340);BackColor=Color.FromArgb(20,27,39);ForeColor=Color.FromArgb(239,243,249);Font=new Font("Segoe UI",10);DoubleBuffered=true;
        Controls.Add(new Label{Text="Brain Hub",Location=new Point(24,20),Size=new Size(285,32),Font=new Font("Segoe UI Semibold",20)});
        Controls.Add(MakeButton("×",new Rectangle(428,17,30,30),()=>Hide()));
        summary.SetBounds(26,60,370,24);summary.ForeColor=Color.FromArgb(159,174,195);Controls.Add(summary);
        string[] labels={"ПРОКСИ  /  ВЫБРАННЫЕ ПРИЛОЖЕНИЯ","ЗАПИСЬ  /  МИКРОФОН И СИСТЕМНЫЙ ЗВУК"};
        for(int i=0;i<Rows;i++){
            int slot=i;var card=new Panel{Location=new Point(20,98+i*92),Size=new Size(440,82),BackColor=Color.FromArgb(31,41,57)};
            card.Paint+=(s,e)=>{using(var brush=new SolidBrush(HubArt.StateColor(states[slot].state))){e.Graphics.SmoothingMode=SmoothingMode.AntiAlias;e.Graphics.FillEllipse(brush,15,32,10,10);}};
            var name=new Label{Text=labels[i],Location=new Point(38,9),Size=new Size(333,17),Font=new Font("Segoe UI Semibold",8),ForeColor=Color.FromArgb(156,172,194)};
            titles[i]=new Label{Location=new Point(38,27),Size=new Size(390,25),Font=new Font("Segoe UI Semibold",11)};
            details[i]=new Label{Location=new Point(38,54),Size=new Size(390,22),Font=new Font("Segoe UI",9),ForeColor=Color.FromArgb(170,184,204)};
            card.Controls.AddRange(new Control[]{name,titles[i],details[i]});cards[i]=card;Controls.Add(card);
        }
        Controls.Add(MakeButton("Chrome через прокси",new Rectangle(20,296,200,30),()=>{Hide();openChrome();}));
        Deactivate+=(s,e)=>{if(!Pinned)Hide();};UpdateStates(states);
    }
    Button MakeButton(string text,Rectangle r,Action click){var b=new Button{Text=text,Bounds=r,FlatStyle=FlatStyle.Flat,BackColor=Color.FromArgb(45,59,78),ForeColor=ForeColor,Cursor=Cursors.Hand};b.FlatAppearance.BorderSize=0;b.Click+=(s,e)=>click();return b;}
    internal void UpdateStates(ComponentState[] value){states=value;int good=0;bool error=false;foreach(var s in states){if(s.state=="healthy")good++;if(s.state=="error")error=true;}summary.Text=error?"Есть ошибка · подробности ниже":good==Rows?"Всё работает":good+" из "+Rows+" работают";for(int i=0;i<Rows;i++){titles[i].Text=states[i].title;details[i].Text=states[i].detail;cards[i].Invalidate();}}
    internal void Popup(bool pinned){Pinned=pinned;ShowInTaskbar=pinned;LastHover=DateTime.Now;Rectangle area=Screen.FromPoint(Cursor.Position).WorkingArea;int x=Math.Max(area.Left,Math.Min(Cursor.Position.X-Width/2,area.Right-Width-12));Location=new Point(x,Math.Max(area.Top,area.Bottom-Height-12));if(!Visible)Show();if(pinned)Activate();}
    protected override void OnPaint(PaintEventArgs e){base.OnPaint(e);using(var p=new Pen(Color.FromArgb(62,78,100)))e.Graphics.DrawRectangle(p,0,0,ClientSize.Width-1,ClientSize.Height-1);}
}
