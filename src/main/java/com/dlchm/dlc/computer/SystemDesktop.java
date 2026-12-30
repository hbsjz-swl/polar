package com.dlchm.dlc.computer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.jna.*;
import com.sun.jna.win32.StdCallLibrary;

import java.awt.GraphicsEnvironment;
import java.awt.Rectangle;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/** Windows UI Automation and Linux AT-SPI. Helpers are fixed, one-shot OS queries. */
final class SystemDesktop implements Desktop {
    interface Win extends StdCallLibrary {
        short GetAsyncKeyState(int key);

        Pointer GetForegroundWindow();

        int GetWindowThreadProcessId(Pointer window, com.sun.jna.ptr.IntByReference pid);

        int GetWindowRect(Pointer window, int[] rect);

        int ShowWindow(Pointer window, int state);

        int SetForegroundWindow(Pointer window);
    }

    interface X extends Library {
        Pointer XOpenDisplay(String name);

        byte XKeysymToKeycode(Pointer display, NativeLong sym);

        int XQueryKeymap(Pointer display, byte[] state);

        int XCloseDisplay(Pointer display);
    }

    private final Win win;
    private X x;
    private Pointer display;
    private int esc;
    private final ObjectMapper json = new ObjectMapper();

    SystemDesktop() {
        win = Platform.isWindows() ? Native.load("user32", Win.class) : null;
        if (win == null) {
            if (!Platform.isLinux() || System.getenv("WAYLAND_DISPLAY") != null)
                throw new IllegalStateException("需要 macOS、Windows 或 Linux X11 桌面");
            x = Native.load("X11", X.class);
            display = x.XOpenDisplay(null);
            if (display == null) throw new IllegalStateException("X11 display unavailable");
            esc = x.XKeysymToKeycode(display, new NativeLong(0xff1b)) & 255;
        }
    }

    public synchronized boolean escape() {
        if (win != null) return win.GetAsyncKeyState(27) < 0;
        byte[] keys = new byte[32];
        if (display == null) return true;
        x.XQueryKeymap(display, keys);
        return (keys[esc / 8] & (1 << (esc % 8))) != 0;
    }

    public synchronized void close() {
        if (display != null) {
            x.XCloseDisplay(display);
            display = null;
        }
    }

    private static String powershell(String operation, String script) throws Exception {
        String code =
                "[Console]::OutputEncoding=[Text.UTF8Encoding]::new($false);$ErrorActionPreference='Stop';"
                        + script;
        return Desktop.run(
                operation,
                System.getenv("SystemRoot") + "\\System32\\WindowsPowerShell\\v1.0\\powershell.exe",
                "-NoProfile",
                "-NonInteractive",
                "-EncodedCommand",
                Base64.getEncoder().encodeToString(code.getBytes(StandardCharsets.UTF_16LE)));
    }

    private static final String WINDOWS =
            """
            Add-Type -AssemblyName UIAutomationClient,UIAutomationTypes,WindowsBase
            $root=[Windows.Automation.AutomationElement]::FromHandle([IntPtr]HANDLE)
            $f=[Windows.Automation.AutomationElement]::FocusedElement
            if(!$f -or $f.Current.ProcessId -ne $root.Current.ProcessId){throw 'focus'}
            function box($c) {
              $r=$c.BoundingRectangle
              @([int]$r.X,[int]$r.Y,[int]$r.Width,[int]$r.Height)
            }
            $items=@()
            if (DETAIL -and !$f.Current.IsPassword) {
              $all=$root.FindAll([Windows.Automation.TreeScope]::Descendants,[Windows.Automation.Condition]::TrueCondition)
              foreach($e in $all){
                try {
                  $c=$e.Current
                  if (!$c.IsOffscreen -and !$c.IsPassword -and $c.IsControlElement) {
                    $items+=@(@{role=$c.ControlType.ProgrammaticName;label=$c.Name;b=(box $c)})
                  }
                } catch {}
                if($items.Count -ge 80){break}
              }
            }
            @{pid=$root.Current.ProcessId;app=(Get-Process -Id $root.Current.ProcessId).ProcessName;title=$root.Current.Name;b=(box $root.Current);secure=$f.Current.IsPassword;items=$items}|ConvertTo-Json -Compress -Depth 5
            """;
    private static final String LINUX =
            """
            import pyatspi as a,json,sys
            d=a.Registry.getDesktop(0)
            app,w=next((p,w) for p in d for w in p if w.getState().contains(a.STATE_ACTIVE))
            def box(e):
                b=e.queryComponent().getExtents(a.DESKTOP_COORDS)
                return [b.x,b.y,b.width,b.height]
            state=dict(pid=app.get_process_id(),app=app.name,title=w.name,b=box(w),secure=False,items=[])
            todo=[w]
            for i in range(800):
                if not todo: break
                e=todo.pop()
                if e.getRole()==a.ROLE_PASSWORD_TEXT:
                    if e.getState().contains(a.STATE_FOCUSED): state['secure']=True
                    continue
                if e.getState().contains(a.STATE_SHOWING):
                    if sys.argv[1]=='1' and len(state['items'])<80:
                        try: state['items'].append(dict(role=e.getRoleName(),label=e.name,b=box(e)))
                        except NotImplementedError: pass
                    todo.extend(list(e)[:150])
            print(json.dumps(state))
            """;

    private Rectangle rect(JsonNode b) {
        Rectangle physical =
                new Rectangle(
                        b.path(0).asInt(), b.path(1).asInt(), b.path(2).asInt(), b.path(3).asInt());
        if (win == null || physical.isEmpty()) return physical;
        // UI Automation returns physical pixels. Java Robot operates on AWT coordinates.
        for (var device : GraphicsEnvironment.getLocalGraphicsEnvironment().getScreenDevices()) {
            var gc = device.getDefaultConfiguration();
            var transform = gc.getDefaultTransform();
            var origin = gc.getBounds();
            double sx = transform.getScaleX(), sy = transform.getScaleY();
            var screen =
                    new Rectangle(
                            origin.x,
                            origin.y,
                            (int) Math.round(origin.width * sx),
                            (int) Math.round(origin.height * sy));
            if (screen.contains(physical.getCenterX(), physical.getCenterY())) {
                return new Rectangle(
                        origin.x + (int) Math.round((physical.x - origin.x) / sx),
                        origin.y + (int) Math.round((physical.y - origin.y) / sy),
                        (int) Math.round(physical.width / sx),
                        (int) Math.round(physical.height / sy));
            }
        }
        return new Rectangle();
    }

    public Window front(boolean elements) throws Exception {
        JsonNode root =
                json.readTree(
                        win == null
                                ? Desktop.run(
                                        "读取前台窗口",
                                        "/usr/bin/python3", "-I", "-c", LINUX, elements ? "1" : "0")
                                : powershell(
                                        "读取前台窗口",
                                        WINDOWS.replace(
                                                        "HANDLE",
                                                        Long.toString(
                                                                Pointer.nativeValue(
                                                                        win.GetForegroundWindow())))
                                                .replace("DETAIL", elements ? "$true" : "$false")));
        List<Element> items = new ArrayList<>();
        for (JsonNode e : root.path("items"))
            items.add(
                    new Element(
                            e.path("role").asText(), e.path("label").asText(), rect(e.path("b"))));
        return new Window(
                root.path("pid").asLong(),
                root.path("app").asText(),
                root.path("title").asText(),
                rect(root.path("b")),
                root.path("secure").asBoolean(true),
                items);
    }

    public String windows() throws Exception {
        return win == null
                ? Desktop.run("查询正在运行的窗口", "/usr/bin/wmctrl", "-lp")
                : powershell(
                        "查询正在运行的窗口",
                        "Get-Process | Where-Object MainWindowHandle | ForEach-Object"
                            + " {if($_.MainWindowHandle -ne 0){\"$($_.Id) $($_.ProcessName)\"}}");
    }

    public void window(String command, String target) throws Exception {
        if ("open".equals(command)) {
            if (!target.matches("[a-zA-Z0-9][a-zA-Z0-9._-]*"))
                throw new IllegalArgumentException("需要应用名称");
            String operation = "启动应用「" + target + "」";
            if (win == null) Desktop.run(operation, "/usr/bin/gtk-launch", target);
            else powershell(operation, "Start-Process -FilePath '" + target + "'");
        } else if ("activate".equals(command)) {
            int pid = Integer.parseInt(target);
            if (win == null)
                Desktop.run(
                        "切换到应用进程 " + pid,
                        "/usr/bin/xdotool",
                        "search",
                        "--onlyvisible",
                        "--pid",
                        "" + pid,
                        "windowactivate",
                        "%1");
            else {
                long id =
                        Long.parseLong(
                                powershell(
                                        "查询应用进程 " + pid + " 的窗口",
                                        "(Get-Process -Id "
                                                + pid
                                                + ").MainWindowHandle.ToInt64()"));
                if (id == 0 || win.SetForegroundWindow(new Pointer(id)) == 0)
                    throw new IllegalStateException("无法激活窗口");
            }
        } else if (win != null) {
            win.ShowWindow(
                    win.GetForegroundWindow(),
                    switch (command) {
                        case "minimize" -> 6;
                        case "maximize" -> 3;
                        case "restore" -> 9;
                        default -> throw new IllegalArgumentException(command);
                    });
        } else if ("minimize".equals(command))
            Desktop.run("最小化前台窗口", "/usr/bin/xdotool", "getactivewindow", "windowminimize");
        else
            Desktop.run(
                    "调整前台窗口（" + command + "）",
                    "/usr/bin/wmctrl",
                    "-r",
                    ":ACTIVE:",
                    "-b",
                    (command.equals("maximize") ? "add" : "remove")
                            + ",maximized_vert,maximized_horz");
    }
}
