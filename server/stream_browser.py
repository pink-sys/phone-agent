#!/usr/bin/env python3
"""月溯 P1 服务器浏览器：常驻会话 + CDP 截屏流（MJPEG）+ 步骤执行。

一个浏览器、一个页面，供两边共用（1 GiB 内存只够一个 Chromium）：
- agent 的 browse 步骤：browse.py exec 不再自己起 Chromium，改走 POST /browse/step
- 人在手机上看直播：GET /stream.mjpeg（CDP screencast 的 JPEG 帧拼成 MJPEG 流）
- 人点按输入：POST /stream/input（坐标点按 / 打字 / 按键 / 滚动）

控制权：同一时间只有一方能动（和前台 P0 同一条规则）。
- control=agent：步骤执行；人一点 viewer 就翻成 user，步骤被拒 CONTROL_USER。
- control=user：人操作；点 viewer 里的「交还给 Agent」翻回 agent。

浏览器线程：Playwright sync API 独占一个线程，命令走队列，帧走最新帧槽。
空闲 10 分钟且无人看、无任务占用时自动关浏览器省内存；下次用再起。
看门狗：一步超时说明浏览器线程卡死了（1 GiB 内存上常驻 Chromium 会越跑越胀），
submit 会杀掉 Chromium 进程、重起浏览器、重试一次；还救不回来就换一个全新会话。
截屏流只在有人看时开：agent 自己跑任务不需要帧，省 CPU 和内存。
"""
import base64
import json
import queue
import subprocess
import threading
import time
from pathlib import Path

VIEWPORT = {"width": 1280, "height": 800}
JPEG_QUALITY = 60
EVERY_NTH_FRAME = 2
IDLE_CLOSE_SECS = 600          # 无人看、无任务占用，10 分钟后关浏览器
CLAIM_STALE_SECS = 120         # 任务认领后 120 秒没新步骤，自动释放（防 exec 死了占着）
STEP_TIMEOUT = 35              # 一步最长等 35 秒（relay /run 是 60 秒，留余量）
EXTRACT_CAP = 12000            # extract 返回文本上限（前台 DOM 摘要 40_000、web_fetch 20_000）
CHROMIUM_ARGS = ["--no-sandbox", "--disable-dev-shm-usage", "--disable-gpu"]


class BrowserSession:
    """单例：一个浏览器线程 + 命令队列 + 最新帧槽 + 控制权/任务认领。"""

    def __init__(self, files_dir: Path):
        self.files_dir = Path(files_dir)
        self._lock = threading.Lock()
        self._cmd_q: "queue.Queue[dict]" = queue.Queue()
        self._running = False
        self._ready = threading.Event()
        self._thread: threading.Thread | None = None
        self._control = "agent"
        self._task_id: str | None = None
        self._task_claim_at = 0.0
        self._last_activity = 0.0
        self._viewers = 0
        self._seq = 0
        self._latest: tuple[int, bytes, float] | None = None
        self._url = ""
        self._title = ""
        self._started_at = 0.0
        self._screencast_on = False

    # ---------- 对外接口（relay 路由调这些，不碰 Playwright） ----------

    def ensure_running(self, timeout=25.0) -> bool:
        """浏览器没在跑就起一个；跑着就直接返回。起不来返回 False。"""
        with self._lock:
            if self._running and self._thread and self._thread.is_alive():
                return True
            old = self._thread
        if old is not None and old.is_alive():
            # 旧线程还活着但已标记停止（被看门狗杀过进程）：等它退出，
            # 别在同一个会话里再起一个线程抢同一个命令队列
            old.join(timeout=3)
            if old.is_alive():
                return False  # 赖着不走，调用方换新会话
        with self._lock:
            if self._running and self._thread and self._thread.is_alive():
                return True
            self._ready.clear()
            self._thread = threading.Thread(target=self._thread_main,
                                            name="stream-browser", daemon=True)
            self._thread.start()
        return self._ready.wait(timeout=timeout) and self._running

    def submit(self, cmd: dict, timeout=STEP_TIMEOUT, _retried=False) -> dict:
        """发一条命令给浏览器线程，等回包。命令里可带 task_id（步骤认领用）。
        超时说明浏览器线程卡死了：杀掉 Chromium 进程、重起浏览器、重试一次；
        还救不回来就换一个全新会话再试一次。"""
        if not self.ensure_running():
            if not _retried:
                return reset_session(self.files_dir).submit(
                    cmd, timeout=timeout, _retried=True)
            return {"ok": False, "error": "browser failed to start"}
        reply: "queue.Queue[dict]" = queue.Queue(maxsize=1)
        cmd = dict(cmd)
        cmd["_reply"] = reply
        self._touch()
        self._cmd_q.put(cmd)
        try:
            return reply.get(timeout=timeout)
        except queue.Empty:
            pass
        if _retried:
            return {"ok": False, "error": "step timeout"}
        print("[stream] step timeout, force-killing wedged browser", flush=True)
        self._force_kill_browser()
        t = self._thread
        if t is not None:
            t.join(timeout=8)
        if not self.ensure_running():
            return reset_session(self.files_dir).submit(
                cmd, timeout=timeout, _retried=True)
        # 重试一次：原命令大概率根本没执行（卡在队列里或卡住的调用里），
        # open/fill 这类是幂等的；input_text 极小概率会多打一次字，可接受
        reply2: "queue.Queue[dict]" = queue.Queue(maxsize=1)
        cmd["_reply"] = reply2
        self._touch()
        self._cmd_q.put(cmd)
        try:
            return reply2.get(timeout=timeout)
        except queue.Empty:
            return {"ok": False, "error": "step timeout"}

    def latest_frame(self):
        """最新一帧 (seq, jpg_bytes, ts)，没有返回 None。"""
        return self._latest

    def viewer_open(self):
        with self._lock:
            self._viewers += 1
            self._last_activity = time.time()

    def viewer_close(self):
        with self._lock:
            self._viewers = max(0, self._viewers - 1)

    def status(self) -> dict:
        with self._lock:
            latest = self._latest
            return {
                "running": self._running,
                "url": self._url,
                "title": self._title,
                "control": self._control,
                "task_id": self._task_id,
                "viewers": self._viewers,
                "frames": self._seq,
                "last_frame_age": round(time.time() - latest[2], 1) if latest else -1,
                "started_at": self._started_at,
            }

    def stop(self):
        """停掉浏览器。优雅停不掉（线程卡在 Playwright 调用里）就杀进程，
        再把状态清干净；再救不回来，调用方下次 ensure_running 会换新会话。"""
        if not self._running:
            self._reset_state()
            return
        self._cmd_q.put({"op": "stop", "_reply": None})
        t = self._thread
        if t is not None:
            t.join(timeout=5)
        if t is not None and t.is_alive():
            self._force_kill_browser()
            t.join(timeout=5)
        self._reset_state()

    def _force_kill_browser(self):
        """卡死的浏览器线程救不回来时，直接杀 Chromium 进程：
        卡住的 Playwright 调用会快速失败，线程随之退出。"""
        try:
            subprocess.run(["pkill", "-f", "chrome-headless"],
                           timeout=5, stdout=subprocess.DEVNULL,
                           stderr=subprocess.DEVNULL)
        except Exception:  # noqa: BLE001
            pass

    def _reset_state(self):
        with self._lock:
            self._running = False
            self._task_id = None
            self._control = "agent"
            self._url = ""
            self._title = ""
            self._latest = None
            self._seq = 0
            self._started_at = 0.0
            self._screencast_on = False

    # ---------- 内部 ----------

    def _touch(self):
        with self._lock:
            self._last_activity = time.time()

    def _on_frame(self, params):
        try:
            data = base64.b64decode(params["data"])
            self._seq += 1
            self._latest = (self._seq, data, time.time())
            self._session.send("Page.screencastFrameAck",
                               {"sessionId": params["sessionId"]})
        except Exception:  # noqa: BLE001 - 一帧坏了就丢，别把线程拖死
            pass

    def _thread_main(self):
        from playwright.sync_api import sync_playwright
        try:
            with sync_playwright() as p:
                browser = p.chromium.launch(args=CHROMIUM_ARGS)
                page = browser.new_page(viewport=VIEWPORT)
                self._page = page
                self._session = page.context.new_cdp_session(page)
                self._session.on("Page.screencastFrame", self._on_frame)
                # 截屏流不在这里开：没人看时不开，省 CPU 和内存，见 _loop
                with self._lock:
                    self._running = True
                    self._started_at = time.time()
                    self._last_activity = time.time()
                    self._control = "agent"
                    self._task_id = None
                self._ready.set()
                self._loop(page)
                try:
                    if self._screencast_on:
                        self._session.send("Page.stopScreencast")
                except Exception:  # noqa: BLE001
                    pass
                browser.close()
        except Exception as e:  # noqa: BLE001 - 浏览器挂了就记下来，下次 ensure_running 会重起
            print(f"[stream] browser thread died: {e}", flush=True)
        finally:
            with self._lock:
                self._running = False
                self._task_id = None
            self._ready.set()

    def _loop(self, page):
        while True:
            try:
                cmd = self._cmd_q.get(timeout=0.05)
            except queue.Empty:
                cmd = None
            if cmd is not None:
                if cmd.get("op") == "stop":
                    return
                self._handle(page, cmd)
            # 泵一下事件循环（screencast 帧就是这时候分发下来的），顺带看空闲
            try:
                page.wait_for_timeout(50)
            except Exception:  # noqa: BLE001
                pass
            # 截屏流只在有人看时开：agent 自己跑任务不需要帧，省 CPU 和内存
            with self._lock:
                want_cast = self._viewers > 0
            if want_cast and not self._screencast_on:
                try:
                    self._session.send("Page.startScreencast", {
                        "format": "jpeg", "quality": JPEG_QUALITY,
                        "maxWidth": VIEWPORT["width"],
                        "maxHeight": VIEWPORT["height"],
                        "everyNthFrame": EVERY_NTH_FRAME,
                    })
                    self._screencast_on = True
                    print("[stream] screencast started", flush=True)
                    # 静止页在截屏流刚开时不产生新帧（CDP 截屏是按损坏推送的），
                    # 先抓一帧当底图，免得用户一进来是空白
                    try:
                        jpg = page.screenshot(type="jpeg", quality=JPEG_QUALITY)
                        with self._lock:
                            self._seq += 1
                            self._latest = (self._seq, jpg, time.time())
                    except Exception:  # noqa: BLE001
                        pass
                except Exception as e:  # noqa: BLE001
                    print(f"[stream] startScreencast failed: {e}", flush=True)
            elif not want_cast and self._screencast_on:
                try:
                    self._session.send("Page.stopScreencast")
                except Exception:  # noqa: BLE001
                    pass
                self._screencast_on = False
            with self._lock:
                idle = time.time() - self._last_activity > IDLE_CLOSE_SECS
                busy = self._viewers > 0 or self._task_id is not None
                if self._task_id and time.time() - self._task_claim_at > CLAIM_STALE_SECS:
                    self._task_id = None  # 认领过期，释放
            if idle and not busy:
                return

    def _handle(self, page, cmd: dict):
        op = cmd.get("op")
        reply: "queue.Queue[dict] | None" = cmd.get("_reply")
        task_id = cmd.get("task_id")

        def done(result: dict):
            if reply is not None:
                result.setdefault("url", self._url)
                result.setdefault("title", self._title)
                result.setdefault("control", self._control)
                reply.put(result)

        # release 不受控制权限制：任务结束（成功/失败）都要放认领
        if op == "release":
            with self._lock:
                if task_id is None or self._task_id == task_id:
                    self._task_id = None
            done({"ok": True})
            return

        # 人从 viewer 输入：翻成 user 控制，再执行
        if op in ("input_click", "input_text", "input_key", "input_scroll", "open"):
            with self._lock:
                self._control = "user"
                self._last_activity = time.time()
            try:
                if op == "open":
                    page.goto(cmd["url"], wait_until="domcontentloaded", timeout=30000)
                elif op == "input_click":
                    page.mouse.click(int(cmd["x"]), int(cmd["y"]))
                elif op == "input_text":
                    page.keyboard.type(str(cmd.get("text", "")))
                elif op == "input_key":
                    key = str(cmd.get("key", "Enter"))
                    if key not in ("Enter", "Backspace", "Tab", "Escape",
                                   "ArrowDown", "ArrowUp", "ArrowLeft", "ArrowRight"):
                        raise ValueError(f"key not allowed: {key}")
                    page.keyboard.press(key)
                elif op == "input_scroll":
                    page.mouse.wheel(0, int(cmd.get("dy", 300)))
                page.wait_for_timeout(150)  # 让新帧下来
                self._refresh_state(page)
                done({"ok": True})
            except Exception as e:  # noqa: BLE001
                done({"ok": False, "error": str(e)})
            return

        # agent 步骤：user 控制时拒绝；任务认领冲突时拒绝
        if op in ("step_open", "step_click", "step_type", "step_wait",
                  "step_shot", "step_extract"):
            with self._lock:
                if self._control == "user":
                    done({"ok": False, "error": "CONTROL_USER"})
                    return
                if self._task_id is None:
                    self._task_id = task_id
                    self._task_claim_at = time.time()
                elif task_id is not None and self._task_id != task_id:
                    done({"ok": False, "error": "BUSY"})
                    return
                self._task_claim_at = time.time()
                self._last_activity = time.time()
            try:
                if op == "step_open":
                    page.goto(cmd["url"], wait_until="domcontentloaded", timeout=30000)
                    res = {"ok": True}
                elif op == "step_click":
                    page.click(cmd["selector"], timeout=10000)
                    res = {"ok": True}
                elif op == "step_type":
                    page.fill(cmd["selector"], cmd.get("text", ""), timeout=10000)
                    res = {"ok": True}
                elif op == "step_wait":
                    page.wait_for_timeout(int(cmd.get("ms", 1000)))
                    res = {"ok": True}
                elif op == "step_shot":
                    name = Path(cmd.get("name") or "shot.png").name
                    page.screenshot(path=str(self.files_dir / name))
                    res = {"ok": True, "last_shot": name}
                elif op == "step_extract":
                    text = page.locator(cmd.get("selector", "body")).inner_text(timeout=10000)
                    res = {"ok": True, "extract": text[:EXTRACT_CAP]}
                else:
                    res = {"ok": False, "error": f"unknown op: {op}"}
                page.wait_for_timeout(150)
                self._refresh_state(page)
                done(res)
            except Exception as e:  # noqa: BLE001
                done({"ok": False, "error": str(e)})
            return

        done({"ok": False, "error": f"unknown op: {op}"})

    def _refresh_state(self, page):
        try:
            self._url = page.url
            self._title = page.title()
        except Exception:  # noqa: BLE001
            pass


# relay.py 里 import 这个单例；不要在 import 时起浏览器，第一次用才起。
SESSION: BrowserSession | None = None


def get_session(files_dir: Path) -> BrowserSession:
    global SESSION
    if SESSION is None:
        SESSION = BrowserSession(files_dir)
    return SESSION


def reset_session(files_dir: Path) -> BrowserSession:
    """旧会话卡死且杀进程也救不回来时，换一个全新的会话对象；
    旧线程留在自己的队列里自生自灭，不再收新命令。"""
    global SESSION
    SESSION = BrowserSession(files_dir)
    return SESSION


def register_stream_routes(app, check, base: Path):
    """把直播相关路由挂到 relay 的 FastAPI app 上。check 是 relay 的 token 校验。"""
    import time as _time
    from fastapi import Header, HTTPException
    from fastapi.responses import FileResponse, StreamingResponse

    files_dir = Path(base) / "files"
    viewer_path = Path(base) / "viewer.html"

    def token_of(x_relay_token, token):
        t = x_relay_token or token
        check(t)
        return t

    @app.post("/browse/step")
    def browse_step(body: dict, x_relay_token: str | None = Header(default=None)):
        check(x_relay_token)
        task_id = str(body.get("task_id") or "")
        op = body.get("op", "")
        step_op = {
            "open": "step_open", "click": "step_click", "type": "step_type",
            "wait": "step_wait", "shot": "step_shot", "extract": "step_extract",
        }.get(op)
        if step_op is None and op != "release":
            raise HTTPException(status_code=400, detail=f"unknown op: {op}")
        s = get_session(files_dir)
        if op == "release":
            return s.submit({"op": "release", "task_id": task_id}, timeout=10)
        cmd = {"op": step_op, "task_id": task_id}
        for k in ("url", "selector", "text", "ms", "name"):
            if k in body:
                cmd[k] = body[k]
        return s.submit(cmd)

    @app.get("/stream/status")
    def stream_status(x_relay_token: str | None = Header(default=None),
                      token: str | None = None):
        token_of(x_relay_token, token)
        return get_session(files_dir).status()

    @app.post("/stream/input")
    def stream_input(body: dict, x_relay_token: str | None = Header(default=None)):
        check(x_relay_token)
        t = body.get("type", "")
        op = {"click": "input_click", "text": "input_text",
              "key": "input_key", "scroll": "input_scroll"}.get(t)
        if op is None:
            raise HTTPException(status_code=400, detail=f"unknown input type: {t}")
        s = get_session(files_dir)
        cmd = {"op": op}
        for k in ("x", "y", "text", "key", "dy"):
            if k in body:
                cmd[k] = body[k]
        return s.submit(cmd, timeout=15)

    @app.post("/stream/open")
    def stream_open(body: dict, x_relay_token: str | None = Header(default=None)):
        check(x_relay_token)
        url = str(body.get("url", ""))
        if not (url.startswith("http://") or url.startswith("https://")):
            raise HTTPException(status_code=400, detail="url must be http(s)")
        return get_session(files_dir).submit({"op": "open", "url": url}, timeout=40)

    @app.post("/stream/control")
    def stream_control(body: dict, x_relay_token: str | None = Header(default=None)):
        check(x_relay_token)
        want = body.get("control", "")
        if want not in ("agent", "user"):
            raise HTTPException(status_code=400, detail="control must be agent/user")
        s = get_session(files_dir)
        with s._lock:
            s._control = want
        return {"ok": True, "control": s._control}

    @app.post("/stream/stop")
    def stream_stop(x_relay_token: str | None = Header(default=None)):
        check(x_relay_token)
        s = get_session(files_dir)
        s.stop()
        return {"ok": True}

    @app.get("/stream/view")
    def stream_view(token: str | None = None):
        check(token)
        if not viewer_path.is_file():
            raise HTTPException(status_code=404, detail="viewer.html missing")
        return FileResponse(viewer_path, media_type="text/html")

    @app.get("/stream.mjpeg")
    def stream_mjpeg(token: str | None = None):
        check(token)
        s = get_session(files_dir)
        if not s.ensure_running():
            raise HTTPException(status_code=503, detail="browser failed to start")
        s.viewer_open()

        def gen():
            last_seq = -1
            last_yield = 0.0
            try:
                while True:
                    frame = s.latest_frame()
                    now = _time.time()
                    if frame and frame[0] != last_seq:
                        last_seq = frame[0]
                        last_yield = now
                        data = frame[1]
                        yield (b"--frame\r\nContent-Type: image/jpeg\r\nContent-Length: "
                               + str(len(data)).encode() + b"\r\n\r\n" + data + b"\r\n")
                    elif frame and now - last_yield > 2.0:
                        # 静态页没新帧：每 2 秒重发最后一帧。既保活，又让
                        # Starlette 在两次 chunk 之间及时发现客户端断连，
                        # viewers 计数才不会在 curl 断开后一直挂着。
                        last_yield = now
                        data = frame[1]
                        yield (b"--frame\r\nContent-Type: image/jpeg\r\nContent-Length: "
                               + str(len(data)).encode() + b"\r\n\r\n" + data + b"\r\n")
                    else:
                        _time.sleep(0.08)
                    if not s._running:
                        break
            finally:
                s.viewer_close()

        return StreamingResponse(
            gen(), media_type="multipart/x-mixed-replace; boundary=frame")
