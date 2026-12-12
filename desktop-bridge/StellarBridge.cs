using System;
using System.Collections.Generic;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Drawing.Imaging;
using System.IO;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Text;
using System.Threading;
using System.Windows.Forms;

namespace StellarBridge
{
    internal static class Program
    {
        [STAThread]
        private static void Main()
        {
            Application.EnableVisualStyles();
            Application.SetCompatibleTextRenderingDefault(false);
            bool createdNew;
            using (var mutex = new Mutex(true, "StellarBridgeSingleInstanceMutex", out createdNew))
            {
                if (!createdNew)
                {
                    MessageBox.Show("StellarBridge is already running in the system tray.", "StellarBridge",
                        MessageBoxButtons.OK, MessageBoxIcon.Information);
                    return;
                }
                Application.Run(new BridgeAppContext());
            }
        }
    }

    internal sealed class BridgeAppContext : ApplicationContext
    {
        private const int DiscoveryPort = 41969;
        private const int UdpPort = 41970;
        private const int TcpPort = 41971;

        private readonly NotifyIcon _trayIcon;
        private readonly StatusForm _statusForm;
        private readonly CancellationTokenSource _cts = new CancellationTokenSource();

        private string _pin;
        private byte[] _hmacKey;
        private UdpClient _udpServer;
        private UdpClient _discoveryServer;
        private TcpListener _tcpListener;

        private volatile bool _audioEnabled;
        private volatile bool _videoEnabled;
        private IPEndPoint _clientAudioEndpoint;
        private DateTime _lastClientHeartbeatUtc = DateTime.MinValue;
        private readonly object _clientLock = new object();
        private readonly List<TcpClient> _videoClients = new List<TcpClient>();

        public BridgeAppContext()
        {
            LoadOrCreatePin();

            var menu = new ContextMenuStrip();
            menu.Items.Add("Show IP & PIN", null, (s, e) => ShowStatus());
            menu.Items.Add("New Pairing PIN", null, (s, e) => RegeneratePin());
            menu.Items.Add(new ToolStripSeparator());
            menu.Items.Add("Exit", null, (s, e) => ExitApp());

            _trayIcon = new NotifyIcon
            {
                Icon = CreateStellarIcon(),
                Text = "StellarBridge (LAN Remote)",
                ContextMenuStrip = menu,
                Visible = true
            };
            _trayIcon.DoubleClick += (s, e) => ShowStatus();

            _statusForm = new StatusForm(this);
            StartServers();
            ShowStatus();
        }

        public string GetPin() { return _pin; }

        public string GetLocalIpSummary()
        {
            var ips = new List<string>();
            try
            {
                foreach (var ni in NetworkInterface.GetAllNetworkInterfaces())
                {
                    if (ni.OperationalStatus != OperationalStatus.Up) continue;
                    if (ni.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;
                    foreach (var ua in ni.GetIPProperties().UnicastAddresses)
                    {
                        if (ua.Address.AddressFamily == AddressFamily.InterNetwork)
                        {
                            string ip = ua.Address.ToString();
                            if (!ip.StartsWith("169.254.")) ips.Add(ip + " (" + ni.Name + ")");
                        }
                    }
                }
            }
            catch { }
            return ips.Count > 0 ? string.Join(Environment.NewLine, ips) : "No active IPv4 adapter found";
        }

        public void RegeneratePin()
        {
            _pin = GenerateRandomPin();
            SavePin(_pin);
            UpdateHmacKey();
            _statusForm.RefreshInfo();
        }

        private void LoadOrCreatePin()
        {
            try
            {
                string dir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "StellarBridge");
                Directory.CreateDirectory(dir);
                string file = Path.Combine(dir, "pin.txt");
                if (File.Exists(file))
                {
                    string read = File.ReadAllText(file).Trim();
                    if (read.Length == 6)
                    {
                        _pin = read;
                        UpdateHmacKey();
                        return;
                    }
                }
            }
            catch { }
            _pin = GenerateRandomPin();
            SavePin(_pin);
            UpdateHmacKey();
        }

        private static string GenerateRandomPin()
        {
            var bytes = new byte[4];
            using (var rng = RandomNumberGenerator.Create()) rng.GetBytes(bytes);
            int val = Math.Abs(BitConverter.ToInt32(bytes, 0)) % 900000 + 100000;
            return val.ToString();
        }

        private static void SavePin(string pin)
        {
            try
            {
                string dir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "StellarBridge");
                Directory.CreateDirectory(dir);
                File.WriteAllText(Path.Combine(dir, "pin.txt"), pin);
            }
            catch { }
        }

        private void UpdateHmacKey()
        {
            using (var sha = SHA256.Create())
            {
                _hmacKey = sha.ComputeHash(Encoding.UTF8.GetBytes("StellarBridge:" + _pin));
            }
        }

        private bool VerifyPacketHmac(byte[] data, int payloadLen)
        {
            if (data.Length != payloadLen + 8) return false;
            using (var hmac = new HMACSHA256(_hmacKey))
            {
                byte[] expected = hmac.ComputeHash(data, 0, payloadLen);
                for (int i = 0; i < 8; i++)
                {
                    if (data[payloadLen + i] != expected[i]) return false;
                }
                return true;
            }
        }

        private void StartServers()
        {
            _discoveryServer = new UdpClient(DiscoveryPort);
            _discoveryServer.EnableBroadcast = true;
            new Thread(() => DiscoveryLoop(_cts.Token)) { IsBackground = true }.Start();

            _udpServer = new UdpClient(UdpPort);
            new Thread(() => UdpInputLoop(_cts.Token)) { IsBackground = true }.Start();

            _tcpListener = new TcpListener(IPAddress.Any, TcpPort);
            _tcpListener.Start();
            new Thread(() => TcpVideoAcceptLoop(_cts.Token)) { IsBackground = true }.Start();

            new Thread(() => WasapiAudioLoop(_cts.Token)) { IsBackground = true }.Start();
            new Thread(() => ScreenVideoLoop(_cts.Token)) { IsBackground = true }.Start();
        }

        private void DiscoveryLoop(CancellationToken ct)
        {
            var remote = new IPEndPoint(IPAddress.Any, 0);
            while (!ct.IsCancellationRequested)
            {
                try
                {
                    byte[] req = _discoveryServer.Receive(ref remote);
                    string msg = Encoding.UTF8.GetString(req);
                    if (msg == "STELLAR_DISCOVER")
                    {
                        string reply = "STELLAR_HOST|" + Environment.MachineName + "|" + UdpPort + "|" + TcpPort;
                        byte[] outBytes = Encoding.UTF8.GetBytes(reply);
                        _discoveryServer.Send(outBytes, outBytes.Length, remote);
                    }
                }
                catch { if (ct.IsCancellationRequested) break; Thread.Sleep(50); }
            }
        }

        private void UdpInputLoop(CancellationToken ct)
        {
            var remote = new IPEndPoint(IPAddress.Any, 0);
            while (!ct.IsCancellationRequested)
            {
                try
                {
                    byte[] data = _udpServer.Receive(ref remote);
                    if (data.Length < 9) continue;
                    int payloadLen = data.Length - 8;
                    if (!VerifyPacketHmac(data, payloadLen)) continue;

                    byte type = data[0];
                    switch (type)
                    {
                        case 0x01: // Mouse move: [type, int16 dx, int16 dy]
                            if (payloadLen >= 5)
                            {
                                short dx = ReadInt16BE(data, 1);
                                short dy = ReadInt16BE(data, 3);
                                NativeInput.MoveMouse(dx, dy);
                            }
                            break;

                        case 0x02: // Mouse scroll: [type, int16 dx, int16 dy]
                            if (payloadLen >= 5)
                            {
                                short dx = ReadInt16BE(data, 1);
                                short dy = ReadInt16BE(data, 3);
                                NativeInput.ScrollMouse(dx, dy);
                            }
                            break;

                        case 0x03: // Mouse button: [type, byte btn, byte action]
                            if (payloadLen >= 3)
                            {
                                NativeInput.MouseButton(data[1], data[2]);
                            }
                            break;

                        case 0x04: // Virtual key: [type, uint16 vk, byte action]
                            if (payloadLen >= 4)
                            {
                                ushort vk = (ushort)ReadInt16BE(data, 1);
                                NativeInput.SendVirtualKey(vk, data[3]);
                            }
                            break;

                        case 0x05: // Unicode text: [type, uint16 len, utf8...]
                            if (payloadLen >= 3)
                            {
                                int len = (ushort)ReadInt16BE(data, 1);
                                if (len > 0 && payloadLen >= 3 + len)
                                {
                                    string text = Encoding.UTF8.GetString(data, 3, len);
                                    NativeInput.SendUnicodeText(text);
                                }
                            }
                            break;

                        case 0x10: // Heartbeat + Audio/Video flags: [type, byte flags, uint16 audioReplyPort]
                            if (payloadLen >= 4)
                            {
                                byte flags = data[1];
                                int replyPort = (ushort)ReadInt16BE(data, 2);
                                lock (_clientLock)
                                {
                                    _audioEnabled = (flags & 0x01) != 0;
                                    _videoEnabled = (flags & 0x02) != 0;
                                    _clientAudioEndpoint = new IPEndPoint(remote.Address, replyPort > 0 ? replyPort : remote.Port);
                                    _lastClientHeartbeatUtc = DateTime.UtcNow;
                                }
                            }
                            break;
                    }
                }
                catch { if (ct.IsCancellationRequested) break; Thread.Sleep(10); }
            }
        }

        private void TcpVideoAcceptLoop(CancellationToken ct)
        {
            while (!ct.IsCancellationRequested)
            {
                try
                {
                    var client = _tcpListener.AcceptTcpClient();
                    client.NoDelay = true;
                    new Thread(() => HandleTcpClient(client, ct)) { IsBackground = true }.Start();
                }
                catch { if (ct.IsCancellationRequested) break; Thread.Sleep(100); }
            }
        }

        private void HandleTcpClient(TcpClient client, CancellationToken ct)
        {
            try
            {
                using (client)
                {
                    var stream = client.GetStream();
                    stream.ReadTimeout = 5000;
                    // Expect auth: [8-byte nonce? No, 8-byte HMAC of "STELLAR_VIDEO"]
                    byte[] auth = new byte[8];
                    int read = 0;
                    while (read < 8)
                    {
                        int n = stream.Read(auth, read, 8 - read);
                        if (n <= 0) return;
                        read += n;
                    }
                    using (var hmac = new HMACSHA256(_hmacKey))
                    {
                        byte[] expected = hmac.ComputeHash(Encoding.UTF8.GetBytes("STELLAR_VIDEO"));
                        for (int i = 0; i < 8; i++)
                        {
                            if (auth[i] != expected[i]) return;
                        }
                    }

                    lock (_videoClients) { _videoClients.Add(client); }
                    while (!ct.IsCancellationRequested && client.Connected)
                    {
                        Thread.Sleep(500);
                    }
                }
            }
            catch { }
            finally
            {
                lock (_videoClients) { _videoClients.Remove(client); }
            }
        }

        private void WasapiAudioLoop(CancellationToken ct)
        {
            uint seq = 0;
            while (!ct.IsCancellationRequested)
            {
                bool active;
                lock (_clientLock)
                {
                    active = _audioEnabled && _clientAudioEndpoint != null &&
                             (DateTime.UtcNow - _lastClientHeartbeatUtc).TotalSeconds < 6.0;
                }
                if (!active)
                {
                    Thread.Sleep(100);
                    continue;
                }

                try
                {
                    WasapiCapture.StreamLoopback(ct, () =>
                    {
                        lock (_clientLock)
                        {
                            return _audioEnabled && (DateTime.UtcNow - _lastClientHeartbeatUtc).TotalSeconds < 6.0;
                        }
                    }, (pcmBytes, pcmLen) =>
                    {
                        IPEndPoint ep;
                        lock (_clientLock) { ep = _clientAudioEndpoint; }
                        if (ep == null || pcmLen <= 0) return;

                        // Chunk into <= 960 byte PCM packets (240 stereo 48kHz samples = 5ms)
                        int offset = 0;
                        while (offset < pcmLen)
                        {
                            int chunk = Math.Min(960, pcmLen - offset);
                            byte[] pkt = new byte[5 + chunk];
                            pkt[0] = 0x20;
                            seq++;
                            pkt[1] = (byte)((seq >> 24) & 0xFF);
                            pkt[2] = (byte)((seq >> 16) & 0xFF);
                            pkt[3] = (byte)((seq >> 8) & 0xFF);
                            pkt[4] = (byte)(seq & 0xFF);
                            Buffer.BlockCopy(pcmBytes, offset, pkt, 5, chunk);
                            _udpServer.Send(pkt, pkt.Length, ep);
                            offset += chunk;
                        }
                    });
                }
                catch
                {
                    Thread.Sleep(400);
                }
            }
        }

        private void ScreenVideoLoop(CancellationToken ct)
        {
            ImageCodecInfo jpegCodec = GetJpegCodec();
            var encParams = new EncoderParameters(1);
            encParams.Param[0] = new EncoderParameter(System.Drawing.Imaging.Encoder.Quality, 50L);

            while (!ct.IsCancellationRequested)
            {
                int clientCount;
                lock (_videoClients) { clientCount = _videoClients.Count; }
                bool active;
                lock (_clientLock)
                {
                    active = _videoEnabled && clientCount > 0 &&
                             (DateTime.UtcNow - _lastClientHeartbeatUtc).TotalSeconds < 6.0;
                }

                if (!active || jpegCodec == null)
                {
                    Thread.Sleep(120);
                    continue;
                }

                try
                {
                    Rectangle bounds = Screen.PrimaryScreen.Bounds;
                    int dstW = 480;
                    int dstH = Math.Max(200, (int)Math.Round(dstW * (bounds.Height / (double)Math.Max(1, bounds.Width))));

                    byte[] jpegBytes;
                    using (var fullBmp = new Bitmap(bounds.Width, bounds.Height, PixelFormat.Format24bppRgb))
                    using (var gFull = Graphics.FromImage(fullBmp))
                    {
                        gFull.CopyFromScreen(bounds.Location, Point.Empty, bounds.Size);
                        using (var scaled = new Bitmap(dstW, dstH, PixelFormat.Format24bppRgb))
                        using (var gScaled = Graphics.FromImage(scaled))
                        {
                            gScaled.InterpolationMode = InterpolationMode.Bilinear;
                            gScaled.DrawImage(fullBmp, 0, 0, dstW, dstH);
                            using (var ms = new MemoryStream())
                            {
                                scaled.Save(ms, jpegCodec, encParams);
                                jpegBytes = ms.ToArray();
                            }
                        }
                    }

                    byte[] frame = new byte[4 + jpegBytes.Length];
                    frame[0] = (byte)((jpegBytes.Length >> 24) & 0xFF);
                    frame[1] = (byte)((jpegBytes.Length >> 16) & 0xFF);
                    frame[2] = (byte)((jpegBytes.Length >> 8) & 0xFF);
                    frame[3] = (byte)(jpegBytes.Length & 0xFF);
                    Buffer.BlockCopy(jpegBytes, 0, frame, 4, jpegBytes.Length);

                    List<TcpClient> snapshot;
                    lock (_videoClients) { snapshot = new List<TcpClient>(_videoClients); }
                    foreach (var c in snapshot)
                    {
                        try
                        {
                            var st = c.GetStream();
                            st.Write(frame, 0, frame.Length);
                        }
                        catch
                        {
                            lock (_videoClients) { _videoClients.Remove(c); }
                            try { c.Close(); } catch { }
                        }
                    }
                }
                catch { }
                Thread.Sleep(75);
            }
        }

        private static ImageCodecInfo GetJpegCodec()
        {
            foreach (var c in ImageCodecInfo.GetImageEncoders())
            {
                if (c.MimeType == "image/jpeg") return c;
            }
            return null;
        }

        private static short ReadInt16BE(byte[] buf, int offset)
        {
            return (short)((buf[offset] << 8) | buf[offset + 1]);
        }

        private void ShowStatus()
        {
            _statusForm.RefreshInfo();
            if (!_statusForm.Visible) _statusForm.Show();
            _statusForm.Activate();
        }

        private void ExitApp()
        {
            _cts.Cancel();
            try { if (_udpServer != null) _udpServer.Close(); } catch { }
            try { if (_discoveryServer != null) _discoveryServer.Close(); } catch { }
            try { if (_tcpListener != null) _tcpListener.Stop(); } catch { }
            _trayIcon.Visible = false;
            _trayIcon.Dispose();
            Application.Exit();
        }

        private static Icon CreateStellarIcon()
        {
            using (var bmp = new Bitmap(32, 32))
            using (var g = Graphics.FromImage(bmp))
            {
                g.SmoothingMode = SmoothingMode.AntiAlias;
                g.Clear(Color.FromArgb(10, 34, 25));
                using (var pen = new Pen(Color.FromArgb(52, 211, 153), 2.2f))
                {
                    g.DrawArc(pen, 5, 5, 22, 22, -70, 290);
                }
                var star = new PointF[]
                {
                    new PointF(16, 7), new PointF(18.5f, 13.5f),
                    new PointF(25, 16), new PointF(18.5f, 18.5f),
                    new PointF(16, 25), new PointF(13.5f, 18.5f),
                    new PointF(7, 16), new PointF(13.5f, 13.5f)
                };
                using (var brush = new SolidBrush(Color.FromArgb(236, 253, 245)))
                {
                    g.FillPolygon(brush, star);
                }
                return Icon.FromHandle(bmp.GetHicon());
            }
        }
    }

    internal sealed class StatusForm : Form
    {
        private readonly BridgeAppContext _ctx;
        private readonly Label _lblInfo;

        public StatusForm(BridgeAppContext ctx)
        {
            _ctx = ctx;
            Text = "StellarBridge - LAN Remote";
            Size = new Size(380, 260);
            FormBorderStyle = FormBorderStyle.FixedDialog;
            MaximizeBox = false;
            StartPosition = FormStartPosition.CenterScreen;
            BackColor = Color.FromArgb(11, 21, 17);
            ForeColor = Color.FromArgb(236, 253, 245);

            _lblInfo = new Label
            {
                Location = new Point(16, 16),
                Size = new Size(336, 145),
                Font = new Font("Segoe UI", 10f)
            };

            var btnNewPin = new Button
            {
                Text = "New PIN",
                Location = new Point(16, 172),
                Size = new Size(100, 32),
                FlatStyle = FlatStyle.Flat,
                BackColor = Color.FromArgb(22, 45, 36),
                ForeColor = Color.White
            };
            btnNewPin.Click += (s, e) => _ctx.RegeneratePin();

            var btnHide = new Button
            {
                Text = "Minimize to Tray",
                Location = new Point(220, 172),
                Size = new Size(132, 32),
                FlatStyle = FlatStyle.Flat,
                BackColor = Color.FromArgb(5, 150, 105),
                ForeColor = Color.White
            };
            btnHide.Click += (s, e) => Hide();

            Controls.Add(_lblInfo);
            Controls.Add(btnNewPin);
            Controls.Add(btnHide);
            FormClosing += (s, e) =>
            {
                if (e.CloseReason == CloseReason.UserClosing)
                {
                    e.Cancel = true;
                    Hide();
                }
            };
        }

        public void RefreshInfo()
        {
            if (InvokeRequired)
            {
                BeginInvoke(new Action(RefreshInfo));
                return;
            }
            _lblInfo.Text =
                "Pairing PIN:  " + _ctx.GetPin() + Environment.NewLine +
                "Ports:  UDP 41970 (Input/Audio)  |  TCP 41971 (Screen)" + Environment.NewLine + Environment.NewLine +
                "Local IPv4 Addresses:" + Environment.NewLine +
                _ctx.GetLocalIpSummary();
        }
    }

    internal static class NativeInput
    {
        private const int INPUT_MOUSE = 0;
        private const int INPUT_KEYBOARD = 1;
        private const uint MOUSEEVENTF_MOVE = 0x0001;
        private const uint MOUSEEVENTF_LEFTDOWN = 0x0002;
        private const uint MOUSEEVENTF_LEFTUP = 0x0004;
        private const uint MOUSEEVENTF_RIGHTDOWN = 0x0008;
        private const uint MOUSEEVENTF_RIGHTUP = 0x0010;
        private const uint MOUSEEVENTF_MIDDLEDOWN = 0x0020;
        private const uint MOUSEEVENTF_MIDDLEUP = 0x0040;
        private const uint MOUSEEVENTF_WHEEL = 0x0800;
        private const uint MOUSEEVENTF_HWHEEL = 0x1000;
        private const uint KEYEVENTF_EXTENDEDKEY = 0x0001;
        private const uint KEYEVENTF_KEYUP = 0x0002;
        private const uint KEYEVENTF_UNICODE = 0x0004;

        [StructLayout(LayoutKind.Sequential)]
        private struct MOUSEINPUT
        {
            public int dx;
            public int dy;
            public uint mouseData;
            public uint dwFlags;
            public uint time;
            public IntPtr dwExtraInfo;
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct KEYBDINPUT
        {
            public ushort wVk;
            public ushort wScan;
            public uint dwFlags;
            public uint time;
            public IntPtr dwExtraInfo;
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct HARDWAREINPUT
        {
            public uint uMsg;
            public ushort wParamL;
            public ushort wParamH;
        }

        [StructLayout(LayoutKind.Explicit)]
        private struct INPUTUNION
        {
            [FieldOffset(0)] public MOUSEINPUT mi;
            [FieldOffset(0)] public KEYBDINPUT ki;
            [FieldOffset(0)] public HARDWAREINPUT hi;
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct INPUT
        {
            public int type;
            public INPUTUNION U;
        }

        [DllImport("user32.dll", SetLastError = true)]
        private static extern uint SendInput(uint nInputs, INPUT[] pInputs, int cbSize);

        public static void MoveMouse(int dx, int dy)
        {
            var inp = new INPUT[1];
            inp[0].type = INPUT_MOUSE;
            inp[0].U.mi.dx = dx;
            inp[0].U.mi.dy = dy;
            inp[0].U.mi.dwFlags = MOUSEEVENTF_MOVE;
            SendInput(1, inp, Marshal.SizeOf(typeof(INPUT)));
        }

        public static void ScrollMouse(int dx, int dy)
        {
            if (dy != 0)
            {
                var inp = new INPUT[1];
                inp[0].type = INPUT_MOUSE;
                inp[0].U.mi.mouseData = unchecked((uint)dy);
                inp[0].U.mi.dwFlags = MOUSEEVENTF_WHEEL;
                SendInput(1, inp, Marshal.SizeOf(typeof(INPUT)));
            }
            if (dx != 0)
            {
                var inp = new INPUT[1];
                inp[0].type = INPUT_MOUSE;
                inp[0].U.mi.mouseData = unchecked((uint)dx);
                inp[0].U.mi.dwFlags = MOUSEEVENTF_HWHEEL;
                SendInput(1, inp, Marshal.SizeOf(typeof(INPUT)));
            }
        }

        public static void MouseButton(byte btn, byte action)
        {
            uint downFlag = btn == 2 ? MOUSEEVENTF_RIGHTDOWN : (btn == 3 ? MOUSEEVENTF_MIDDLEDOWN : MOUSEEVENTF_LEFTDOWN);
            uint upFlag = btn == 2 ? MOUSEEVENTF_RIGHTUP : (btn == 3 ? MOUSEEVENTF_MIDDLEUP : MOUSEEVENTF_LEFTUP);
            if (action == 1 || action == 2)
            {
                var inp = new INPUT[1];
                inp[0].type = INPUT_MOUSE;
                inp[0].U.mi.dwFlags = action == 1 ? downFlag : upFlag;
                SendInput(1, inp, Marshal.SizeOf(typeof(INPUT)));
            }
            else if (action == 3)
            {
                var inp = new INPUT[2];
                inp[0].type = INPUT_MOUSE;
                inp[0].U.mi.dwFlags = downFlag;
                inp[1].type = INPUT_MOUSE;
                inp[1].U.mi.dwFlags = upFlag;
                SendInput(2, inp, Marshal.SizeOf(typeof(INPUT)));
            }
        }

        public static void SendVirtualKey(ushort vk, byte action)
        {
            bool ext = IsExtendedKey(vk);
            uint extFlag = ext ? KEYEVENTF_EXTENDEDKEY : 0;
            if (action == 1 || action == 2)
            {
                var inp = new INPUT[1];
                inp[0].type = INPUT_KEYBOARD;
                inp[0].U.ki.wVk = vk;
                inp[0].U.ki.dwFlags = extFlag | (action == 2 ? KEYEVENTF_KEYUP : 0);
                SendInput(1, inp, Marshal.SizeOf(typeof(INPUT)));
            }
            else if (action == 3)
            {
                var inp = new INPUT[2];
                inp[0].type = INPUT_KEYBOARD;
                inp[0].U.ki.wVk = vk;
                inp[0].U.ki.dwFlags = extFlag;
                inp[1].type = INPUT_KEYBOARD;
                inp[1].U.ki.wVk = vk;
                inp[1].U.ki.dwFlags = extFlag | KEYEVENTF_KEYUP;
                SendInput(2, inp, Marshal.SizeOf(typeof(INPUT)));
            }
        }

        public static void SendUnicodeText(string text)
        {
            if (string.IsNullOrEmpty(text)) return;
            var list = new List<INPUT>(text.Length * 2);
            foreach (char ch in text)
            {
                var down = new INPUT { type = INPUT_KEYBOARD };
                down.U.ki.wScan = ch;
                down.U.ki.dwFlags = KEYEVENTF_UNICODE;
                var up = new INPUT { type = INPUT_KEYBOARD };
                up.U.ki.wScan = ch;
                up.U.ki.dwFlags = KEYEVENTF_UNICODE | KEYEVENTF_KEYUP;
                list.Add(down);
                list.Add(up);
            }
            var arr = list.ToArray();
            SendInput((uint)arr.Length, arr, Marshal.SizeOf(typeof(INPUT)));
        }

        private static bool IsExtendedKey(ushort vk)
        {
            return (vk >= 0x21 && vk <= 0x28) || vk == 0x2D || vk == 0x2E || vk == 0x5B || vk == 0x5C || vk == 0xA3 || vk == 0xA5;
        }
    }

    internal static class WasapiCapture
    {
        private const int AUDCLNT_SHAREMODE_SHARED = 0;
        private const uint AUDCLNT_STREAMFLAGS_LOOPBACK = 0x00020000;
        private const int AUDCLNT_BUFFERFLAGS_SILENT = 0x2;

        [StructLayout(LayoutKind.Sequential)]
        private struct WAVEFORMATEX
        {
            public ushort wFormatTag;
            public ushort nChannels;
            public uint nSamplesPerSec;
            public uint nAvgBytesPerSec;
            public ushort nBlockAlign;
            public ushort wBitsPerSample;
            public ushort cbSize;
        }

        [ComImport, Guid("A95664D2-9614-4F35-A746-DE8DB63617E6"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
        private interface IMMDeviceEnumerator
        {
            int EnumAudioEndpoints(int dataFlow, int dwStateMask, out IntPtr ppDevices);
            int GetDefaultAudioEndpoint(int dataFlow, int role, out IMMDevice ppEndpoint);
        }

        [ComImport, Guid("D666063F-1587-4E43-81F1-B948E807363F"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
        private interface IMMDevice
        {
            int Activate(ref Guid iid, int dwClsCtx, IntPtr pActivationParams, [MarshalAs(UnmanagedType.IUnknown)] out object ppInterface);
        }

        [ComImport, Guid("1CB9AD4C-DBFA-4C32-B178-C2F568A703B2"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
        private interface IAudioClient
        {
            int Initialize(int shareMode, uint streamFlags, long hnsBufferDuration, long hnsPeriodicity, IntPtr pFormat, IntPtr audioSessionGuid);
            int GetBufferSize(out uint pNumBufferFrames);
            int GetStreamLatency(out long phnsLatency);
            int GetCurrentPadding(out uint pNumPaddingFrames);
            int IsFormatSupported(int shareMode, IntPtr pFormat, out IntPtr ppClosestMatch);
            int GetMixFormat(out IntPtr ppDeviceFormat);
            int GetDevicePeriod(out long phnsDefaultDevicePeriod, out long phnsMinimumDevicePeriod);
            int Start();
            int Stop();
            int Reset();
            int SetEventHandle(IntPtr eventHandle);
            int GetService(ref Guid riid, [MarshalAs(UnmanagedType.IUnknown)] out object ppv);
        }

        [ComImport, Guid("C8ADBD64-E71E-48a0-A4DE-185C395CD317"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
        private interface IAudioCaptureClient
        {
            int GetBuffer(out IntPtr ppData, out uint pNumFramesToRead, out uint pdwFlags, out ulong pu64DevicePosition, out ulong pu64QPCPosition);
            int ReleaseBuffer(uint numFramesRead);
            int GetNextPacketSize(out uint pNumFramesInNextPacket);
        }

        public static void StreamLoopback(CancellationToken ct, Func<bool> keepRunning, Action<byte[], int> onPcm48kStereo16)
        {
            Type enumType = Type.GetTypeFromCLSID(new Guid("BCDE0395-E52F-467C-8E3D-C4579291692E"));
            var enumerator = (IMMDeviceEnumerator)Activator.CreateInstance(enumType);
            IMMDevice device;
            Marshal.ThrowExceptionForHR(enumerator.GetDefaultAudioEndpoint(0, 1, out device)); // eRender, eMultimedia

            Guid iidAudioClient = new Guid("1CB9AD4C-DBFA-4C32-B178-C2F568A703B2");
            object acObj;
            Marshal.ThrowExceptionForHR(device.Activate(ref iidAudioClient, 23, IntPtr.Zero, out acObj));
            var audioClient = (IAudioClient)acObj;

            IntPtr fmtPtr;
            Marshal.ThrowExceptionForHR(audioClient.GetMixFormat(out fmtPtr));
            var fmt = (WAVEFORMATEX)Marshal.PtrToStructure(fmtPtr, typeof(WAVEFORMATEX));
            bool isFloat = fmt.wBitsPerSample == 32 && (fmt.wFormatTag == 3 || fmt.wFormatTag == 0xFFFE);
            int channels = Math.Max(1, (int)fmt.nChannels);
            uint sampleRate = fmt.nSamplesPerSec;

            Marshal.ThrowExceptionForHR(audioClient.Initialize(AUDCLNT_SHAREMODE_SHARED, AUDCLNT_STREAMFLAGS_LOOPBACK, 200000, 0, fmtPtr, IntPtr.Zero));
            Marshal.FreeCoTaskMem(fmtPtr);

            Guid iidCapture = new Guid("C8ADBD64-E71E-48a0-A4DE-185C395CD317");
            object capObj;
            Marshal.ThrowExceptionForHR(audioClient.GetService(ref iidCapture, out capObj));
            var capture = (IAudioCaptureClient)capObj;

            Marshal.ThrowExceptionForHR(audioClient.Start());
            byte[] outBuf = new byte[16384];
            try
            {
                while (!ct.IsCancellationRequested && keepRunning())
                {
                    uint nextFrames;
                    capture.GetNextPacketSize(out nextFrames);
                    if (nextFrames == 0)
                    {
                        Thread.Sleep(4);
                        continue;
                    }

                    while (nextFrames > 0 && !ct.IsCancellationRequested && keepRunning())
                    {
                        IntPtr dataPtr;
                        uint numFrames;
                        uint flags;
                        ulong devPos, qpcPos;
                        int hr = capture.GetBuffer(out dataPtr, out numFrames, out flags, out devPos, out qpcPos);
                        if (hr < 0 || numFrames == 0) break;

                        try
                        {
                            if ((flags & AUDCLNT_BUFFERFLAGS_SILENT) == 0 && dataPtr != IntPtr.Zero)
                            {
                                int outBytes = ConvertTo48kStereo16(dataPtr, (int)numFrames, channels, sampleRate, isFloat, ref outBuf);
                                if (outBytes > 0) onPcm48kStereo16(outBuf, outBytes);
                            }
                        }
                        finally
                        {
                            capture.ReleaseBuffer(numFrames);
                        }
                        capture.GetNextPacketSize(out nextFrames);
                    }
                }
            }
            finally
            {
                try { audioClient.Stop(); } catch { }
            }
        }

        private static int ConvertTo48kStereo16(IntPtr srcPtr, int frames, int srcChannels, uint srcRate, bool isFloat, ref byte[] outBuf)
        {
            double ratio = 48000.0 / Math.Max(8000u, srcRate);
            int dstFrames = (int)Math.Floor(frames * ratio);
            int needed = dstFrames * 4;
            if (outBuf.Length < needed) outBuf = new byte[needed];

            if (isFloat)
            {
                float[] src = new float[frames * srcChannels];
                Marshal.Copy(srcPtr, src, 0, src.Length);
                for (int i = 0; i < dstFrames; i++)
                {
                    int srcIdx = Math.Min(frames - 1, (int)(i / ratio));
                    float l = src[srcIdx * srcChannels];
                    float r = srcChannels > 1 ? src[srcIdx * srcChannels + 1] : l;
                    short sl = ClampFloatToShort(l);
                    short sr = ClampFloatToShort(r);
                    int o = i * 4;
                    outBuf[o] = (byte)(sl & 0xFF);
                    outBuf[o + 1] = (byte)((sl >> 8) & 0xFF);
                    outBuf[o + 2] = (byte)(sr & 0xFF);
                    outBuf[o + 3] = (byte)((sr >> 8) & 0xFF);
                }
            }
            else
            {
                short[] src = new short[frames * srcChannels];
                Marshal.Copy(srcPtr, src, 0, src.Length);
                for (int i = 0; i < dstFrames; i++)
                {
                    int srcIdx = Math.Min(frames - 1, (int)(i / ratio));
                    short sl = src[srcIdx * srcChannels];
                    short sr = srcChannels > 1 ? src[srcIdx * srcChannels + 1] : sl;
                    int o = i * 4;
                    outBuf[o] = (byte)(sl & 0xFF);
                    outBuf[o + 1] = (byte)((sl >> 8) & 0xFF);
                    outBuf[o + 2] = (byte)(sr & 0xFF);
                    outBuf[o + 3] = (byte)((sr >> 8) & 0xFF);
                }
            }
            return needed;
        }

        private static short ClampFloatToShort(float v)
        {
            if (v > 1f) v = 1f;
            else if (v < -1f) v = -1f;
            return (short)(v * 32767f);
        }
    }
}
