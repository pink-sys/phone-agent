#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
手机端 agent loop 的离线验证（不需要真机、不需要模拟器、不需要账号）。

做法：
  1. 起一个假的 /v2/chat/completions，按剧本回 SSE（含分片的 tool_calls）；
  2. 把 CloudClient / AgentLoop / PhoneTools / ScreenOutline 编译成 JVM 字节码；
  3. 用一台假设备（有 bounds 的界面树）跑完整任务，核对模型选择的序号是否被换成正确坐标。

这几件事在真机上最不容易发现，所以必须先在这里压住：
  · SSE 分片拼接（content 和 tool_calls.arguments 都是增量的）
  · 序号 → 中心点坐标的换算
  · 点完之后旧序号作废
  · 401 自动刷新后重试
"""

import io
import json
import os
import re
import shutil
import socket
import struct
import subprocess
import sys
import tempfile
import threading
import time
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
TOOLS = os.environ.get("WB_ANDROID_TOOLS", r"E:/box/android-tools")
LIB = os.path.join(TOOLS, "lib")
JAVA_BIN = os.path.join(TOOLS, "jdk-17.0.20.1+1", "bin")
SRC = os.path.join(ROOT, "app", "src", "main", "java", "cn", "wbphone", "agent")

CORE_FILES = [
    "Config.kt",
    # 构建产物（凭证来自仓库外的 secrets.properties），由 build() 现场生成，不拷贝
    "Secrets.kt",
    "DeviceApi.kt",
    "ScreenOutline.kt",
    "Approval.kt",
    "KeeperPlan.kt",
    "ReconnectPlan.kt",
    "ModelRegistry.kt",
    # 免 key 搜索的冷却守卫：纯 JVM、只吃假时钟，三次失败/冷却/到期三条边界都靠它
    "SearchFallback.kt",
    # 多 Provider：通道/模型选择与存储串解析（纯 JVM，迁移与回落全靠它判对）
    "Provider.kt",
    # 压缩阈值按模型窗口算（原来是编译期常量 96_000，小窗口模型一接就废）
    "CompactionPolicy.kt",
    "TokenInfo.kt",
    "GatewayPlan.kt",
    "GatewayWire.kt",
    "PhoneLease.kt",
    "PhoneTools.kt",
    "PhonePrompt.kt",
    "Workbench.kt",
    # 前台浏览器：纯 JVM 的桥接口 + DOM 脚本 + 参数校验（WebView 那半在 BrowserPage.kt，
    # 含 Android API，不进 JVM 清单）。Workbench 引用它，缺了 harness 直接编不过。
    "BrowserKit.kt",
    # 状态卡的数据模型（状态词状态机 + 任务账）：纯 JVM，harness 要直接驱动
    # 「开任务 → 切页 → 暂停 → 继续」这条链路，所以它必须能编进测试。
    "BrowserCard.kt",
    # 聊天列表的「还贴着底吗」判定：纯几何、纯 JVM。边界（内容不够一屏 / 差一点点 / 翻上去）
    # 直接在 harness 里喂数验，不用真机连点十几轮
    "ChatScroll.kt",
    # 服务器浏览器（relay browse）的状态映射：状态词宽松判 + task_id 三路找，
    # 全是对着一段 JSON 的判断，纯 JVM 才能把「done/error/user」这些词钉死。
    # 联网络的那半在 RelayWatch.kt，不进 JVM 清单。
    "RelayCard.kt",
    "PptxWriter.kt",
    "DocxWriter.kt",
    "OfficeText.kt",
    "Memory.kt",
    # 会话结束复盘：纯 JVM，能直接测门槛/提示词/解析/真写盘
    "MemoryReview.kt",
    # 每早简报的「说什么」（纯 JVM；Android 侧的读数据/通知/开关同步在 BriefingRunner.kt）
    "Briefing.kt",
    "Skill.kt",
    # MCP 外部工具服务（纯 JVM JSON-RPC over HTTP）：harness 里起假服务真连
    "McpClient.kt",
    # 拓展页数据层（缓存 + 生词本 + 工具信封解析）：纯 JVM，六张卡共用
    "ExtensionsData.kt",
    # 查包裹：单号校验、HTML 剥除、状态归一、在途/签收统计（纯 JVM）
    "ParcelsData.kt",
    # 搜菜谱：搜索/详情解析、缓存 TTL、关键词与 id 去重（纯 JVM；页面含 ImageView 不进 JVM 清单）
    "RecipeData.kt",
    # 查词：词条解析（音标/释义/词组/例句）+ 本地词条缓存 + 发音地址（纯 JVM）
    "DictData.kt",
    "Marked.kt",
    "VoiceText.kt",
    "Iat.kt",
    "FileText.kt",
    "SessionStore.kt",
    "ScheduledTask.kt",
    "ScheduledTaskStore.kt",
    # 定时任务工具（纯 JVM 解析层）：模型把「每天 8 点…」写成真任务
    "ScheduleTool.kt",
    "TranscriptText.kt",
    "Errors.kt",
    "CloudClient.kt",
    "AgentLoop.kt",
    # 工具抽象 + 子代理：loop 只认 Toolbox 接口，子代理是另一套只读工具箱
    "Toolbox.kt",
    "SubAgent.kt",
    # HTML 渲染的本机回环 HTTP 服务（纯 JVM，能真起真连）
    "ArtifactServer.kt",
    # 文本截图的排版层（纯 JVM）：折行/列宽在 harness 里跑真断言
    "ShotText.kt",
    # xlsx 生成与读取（纯 JVM 真产物，harness 里解包断言）
    "XlsxWriter.kt",
    # 图表的布局层（纯 JVM）：刻度/坐标在 harness 里跑真断言；ChartShot 是 Android 像素层
    "ChartText.kt",
    # tar.gz 解包器（纯 JVM）：Python rootfs 就靠它落盘，头解析/越界拒绝在 harness 里真断言
    "TarGz.kt",
]

try:
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
except Exception:
    pass

passed = []
failed = []


def check(name, cond, detail=""):
    if cond:
        passed.append(name)
        print("  [ok] " + name)
    else:
        failed.append("%s — %s" % (name, detail))
        print("  [!!] %s — %s" % (name, detail))


# ---------------------------------------------------------------- SSE 剧本

def frame(delta, finish=None):
    obj = {"choices": [{"delta": delta}]}
    if finish:
        obj["choices"][0]["finish_reason"] = finish
    return "data: " + json.dumps(obj, ensure_ascii=False) + "\n\n"


def tool_frames(call_id, name, arg_pieces, index=0):
    out = [frame({"tool_calls": [
        {"index": index, "id": call_id, "type": "function", "function": {"name": name, "arguments": ""}}
    ]})]
    for piece in arg_pieces:
        out.append(frame({"tool_calls": [{"index": index, "function": {"arguments": piece}}]}))
    return out


def text_frames(*pieces):
    return [frame({"content": p}) for p in pieces]


def usage_frame(prompt, completion):
    """真实上游会在流末尾报 token 用量。子代理的账单能不能算进本轮，全靠这一帧。"""
    obj = {"choices": [{"delta": {}}], "usage": {"prompt_tokens": prompt, "completion_tokens": completion}}
    return "data: " + json.dumps(obj, ensure_ascii=False) + "\n\n"


def reasoning_frames(*pieces):
    """思考流：上游把「想」的过程单独发在 reasoning_content 里，正文要等思考结束才开始。"""
    return [frame({"reasoning_content": p}) for p in pieces]


def with_model(raw, model):
    """把 model 字段塞进一帧 data: 里，模拟真网关的回显。"""
    if not raw.startswith("data: "):
        return raw
    try:
        obj = json.loads(raw[6:].strip())
    except Exception:
        return raw
    obj["model"] = model
    return "data: " + json.dumps(obj, ensure_ascii=False) + "\n\n"


DONE = "data: [DONE]\n\n"


def is_summary_request(parsed):
    """摘要调用：一条 user 消息、提示词带「压缩器」，没有 system/工具表。"""
    msgs = parsed.get("messages") or []
    return len(msgs) == 1 and "压缩器" in json.dumps(msgs, ensure_ascii=False)

# PA：一个回合里同时发两个工具调用（真机实录：模型说「派 task，同时自己再搜」，
# 引擎串行执行让 task 独占九十秒）。假工具各睡 400ms，并行必须明显快于串行 800ms。
SCENARIO_PA = [
    [
        frame({"tool_calls": [
            {"index": 0, "id": "p1", "type": "function",
             "function": {"name": "web_search", "arguments": "{}"}},
            {"index": 1, "id": "p2", "type": "function",
             "function": {"name": "web_fetch", "arguments": "{}"}},
        ]}),
    ],
]

# PB：和 PA 同款两个工具调用，但工具返回带预览图（ToolResult.imageDataUrl）——
# 验证图消息攒到整轮 tool 结果入账完才追加。真机实录（2026-11-25）：连续两次
# image_view 时 user 图消息插进 tool 流中间，服务端 400 code 11148。
SCENARIO_PB = [
    [
        frame({"tool_calls": [
            {"index": 0, "id": "b1", "type": "function",
             "function": {"name": "web_search", "arguments": "{}"}},
            {"index": 1, "id": "b2", "type": "function",
             "function": {"name": "web_fetch", "arguments": "{}"}},
        ]}),
    ],
]

# A：五步工具调用，最后给结论。arguments 故意切成两片，验证增量拼接。
SCENARIO_A = [
    tool_frames("c1", "phone_status", ["{}"]),
    tool_frames("c2", "phone_read_screen", ["{}"]),
    tool_frames("c3", "phone_tap", ['{"ind', 'ex":2}']),
    tool_frames("c4", "phone_read_screen", ["{}"]),
    tool_frames("c5", "phone_tap", ['{"index"', ":2}"]),
    text_frames("你的手机是 ", "**Android 14**。"),
]

# C：纯文本分片
SCENARIO_C = text_frames("你好", "，我是手机", "上的助手。")

# D：一句话就结束，不调工具
SCENARIO_D = text_frames("你好！", "有什么可以帮你的？")

# E：连续截两次图，验证图片消息的注入与旧图降级
SCENARIO_E = [
    tool_frames("e1", "phone_screenshot", ["{}"]),
    tool_frames("e2", "phone_screenshot", ["{}"]),
    text_frames("屏幕上能看到两个按钮。"),
]

# F：付款页上点「确认支付」——闸门应该拦在设备之前
SCENARIO_F = [
    tool_frames("f1", "phone_read_screen", ["{}"]),
    tool_frames("f2", "phone_tap", ['{"index":', '3}']),
    text_frames("这一步我停下了，", "需要你自己确认。"),
]

# G：被拒了还一直点——第三次之后必须收手
SCENARIO_G = [
    tool_frames("g1", "phone_read_screen", ["{}"]),
    tool_frames("g2", "phone_tap", ['{"index":3}']),
    tool_frames("g3", "phone_tap", ['{"index":3}']),
    tool_frames("g4", "phone_tap", ['{"index":3}']),
    text_frames("（不该走到这里）"),
]

# H：两个任务，中间隔一次进程重启——恢复的历史要跟着第二个任务一起发出去
SCENARIO_H = [
    tool_frames("h1", "phone_read_screen", ["{}"]),
    text_frames("好的，打开了。"),
    text_frames("我还记得刚才打开了设置。"),
]

# I：同一个客户端连发两次，中间换模型——第二次请求的 model 必须是新值
SCENARIO_I = [text_frames("第一答复"), text_frames("第二答复")]

# X：思考 + 工具 + 正文。思考要跟着消息落盘（_think），发回上游前必须剥掉。
SCENARIO_X = [
    [*reasoning_frames("先读屏看看", "有没有可点的东西。"), *tool_frames("x1", "phone_read_screen", ["{}"])],
    [*reasoning_frames("看清楚了，", "可以直接答。"), *text_frames("屏幕上是一个设置页。")],
    text_frames("接着答：还是那个设置页。"),
]

counters = {"SUB": 0, "SUBF": 0, "S": 0, "IG": 0, "IH": 0, "NB": 0, "A": 0, "B": 0, "C": 0, "D": 0, "E": 0, "F": 0, "G": 0, "H": 0, "I": 0, "J": 0, "K": 0, "L": 0, "M": 0, "N": 0, "O": 0, "P": 0, "Q": 0, "R": 0, "T": 0, "TN": 0, "U": 0, "V": 0, "W": 0, "X": 0, "Y": 0, "Z": 0, "LEN": 0, "EC": 0, "TL": 0, "MT": 0, "IM": 0, "PA": 0, "PB": 0, "CC": 0, "SUBW": 0, "MS": 0, "MF": 0, "ML": 0, "RV": 0, "CO": 0, "L0": 0, "NULL": 0}

# 「CC」剧本跑几轮工具往返（每轮约 1 万字）。10 轮凑够 10 万字：正好触发一次压缩。
CC_ROUNDS = 10
# 「CO」剧本：3 轮各 1.2 万字 ≈ 3.6 万字——低于 COMPACT_AT_CHARS（9.6 万），
# 所以引擎自己的压缩不会先跑；但配上系统提示和工具表，已经超过一个 32K 窗口。
# 这正是真机里最常见的死法：压缩还没来得及做，上游先拒了。
CO_ROUNDS = 3
auth_headers = []
requests_by_scenario = {}
get_paths = []


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):
        pass

    def do_GET(self):
        """工作台抓网页用。返回一页带标签的 HTML，验证「转纯文本」全链路。"""
        get_paths.append(self.path)
        body = (
            "<html><head><title>t</title><style>p{color:red}</style></head><body>"
            "<h1>工作台测试页</h1><p>正文内容</p>"
            "<script>var x = 1;</script></body></html>"
        ).encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_POST(self):
        length = int(self.headers.get("Content-Length") or 0)
        raw = self.rfile.read(length) if length else b""

        path = self.path
        scenario = path.split("/")[1] if path.startswith("/") else ""
        auth_headers.append((scenario, self.headers.get("Authorization", "")))
        try:
            parsed = json.loads(raw) if raw else {}
        except Exception:
            parsed = {}
        requests_by_scenario.setdefault(scenario, []).append(parsed)
        # 真网关会把「实际用的模型」回显在流里。假服务器也得这么做，
        # 否则客户端那条「请求 ≠ 回显」的核对永远跑不到。
        self.resp_model = parsed.get("model")

        if scenario == "B":
            counters["B"] += 1
            if counters["B"] == 1:
                body = json.dumps({"code": 401, "msg": "token expired"}).encode()
                self.send_response(401)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
                return
            self.stream([*text_frames("可以")])

        elif scenario == "A":
            i = counters["A"]
            counters["A"] += 1
            script = SCENARIO_A[i] if i < len(SCENARIO_A) else text_frames("（剧本用完了）")
            self.stream(script)

        # PA：一回合两个工具调用，验证并行执行（详见 SCENARIO_PA 注释）。
        # 必须按次数切剧本：第 1 轮发两个工具调用，第 2 轮给结论——
        # 不然模型每轮都收到同样的两个 tool_calls，工具会循环跑到 maxTurns。
        elif scenario == "PA":
            i = counters["PA"]
            counters["PA"] += 1
            if i == 0:
                self.stream(SCENARIO_PA[0])
            else:
                self.stream(text_frames("两个都跑完了。"))

        # PB：两个带预览图的工具调用 → 图消息必须排在全部 tool 消息之后
        elif scenario == "PB":
            i = counters["PB"]
            counters["PB"] += 1
            if i == 0:
                self.stream(SCENARIO_PB[0])
            else:
                self.stream(text_frames("两张图都看完了。"))

        # SUBF：子代理连续抓取失败 → 引擎熔断（真机实录：GitHub 不可达时
        # 子代理换镜像连抓 39 步 ×15 秒超时，用户干等 14 分钟）。
        elif scenario == "SUBF":
            counters["SUBF"] += 1
            if counters["SUBF"] == 1:
                script = [frame({"tool_calls": [
                    {"index": i, "id": "f%d" % i, "type": "function",
                     "function": {"name": "web_fetch",
                                  "arguments": json.dumps({"url": "https://github.com/x%d" % i})}}
                    for i in range(4)
                ]}), frame({}, finish="tool_calls"), usage_frame(200, 20)]
            else:
                script = [*text_frames("（熔断后不该再被调到）"), usage_frame(10, 1)]
            self.stream(script)

        # SUBL：子代理永远不给结论，每轮都发一个 fs_list。用来验「子代理不自动续跑」——
        # 真机实录：10 轮被自动续成 30 轮，3 个子代理并排跑了 19 分钟。
        elif scenario == "SUBL":
            counters["SUBL"] = counters.get("SUBL", 0) + 1
            self.stream([frame({"tool_calls": [
                {"index": 0, "id": "l0", "type": "function",
                 "function": {"name": "fs_list", "arguments": json.dumps({"path": "."})}}
            ]}), frame({}, finish="tool_calls"), usage_frame(100, 10)])

        # SUBW：子代理在收尾提醒（WRAP_UP_NUDGE）进历史前一直发工具调用，
        # 提醒一到就交纯文字结论。验「剩 2 轮时引擎替它喊收工」——
        # 真机实录：3 个子代理 10 轮全在搜索，没有一个交结论，全灭于 SUB_INCOMPLETE。
        elif scenario == "SUBW":
            counters["SUBW"] += 1
            msgs = parsed.get("messages") or []
            seen_wrap = any(
                isinstance(m.get("content"), str) and "引擎提醒" in m["content"]
                for m in msgs
            )
            if seen_wrap:
                self.stream([*text_frames("结论：查到了，全部信息如下。"), usage_frame(400, 50)])
            else:
                self.stream([frame({"tool_calls": [
                    {"index": 0, "id": "w%d" % counters["SUBW"], "type": "function",
                     "function": {"name": "fs_list", "arguments": json.dumps({"path": "."})}}
                ]}), frame({}, finish="tool_calls"), usage_frame(100, 10)])

        # SUBSLOW：每轮先睡 0.4 秒再发工具调用。验「墙钟到点收工」（真机实录：
        # 一次抓取最坏 35 秒，十轮就是十几分钟，用户在等一个不会来的结论）。
        elif scenario == "SUBSLOW":
            counters["SUBSLOW"] = counters.get("SUBSLOW", 0) + 1
            time.sleep(0.4)
            self.stream([frame({"tool_calls": [
                {"index": 0, "id": "s0", "type": "function",
                 "function": {"name": "fs_list", "arguments": json.dumps({"path": "."})}}
            ]}), frame({}, finish="tool_calls"), usage_frame(100, 10)])

        # Z：空回复。模型偶发交白卷（无文字、无工具调用、finish=stop）——
        # 旧逻辑直接 onFinished("")，界面显示「已完成」却一句话没有。
        # 第 1 次白卷后 loop 必须替用户推一把（EMPTY_NUDGE）再问一次。
        elif scenario == "Z":
            i = counters["Z"]
            counters["Z"] += 1
            if i == 0:
                self.stream([frame({}, finish="stop")])
            else:
                self.stream(text_frames("第二次正常答了。"))

        elif scenario == "C":
            counters["C"] += 1
            self.stream(SCENARIO_C)

        elif scenario == "D":
            counters["D"] += 1
            self.stream(SCENARIO_D)

        # NULL：硅基流动的 SSE——思考阶段每个 chunk 都显式带 `"content": null`。
        # Android 的 org.json 会把它读成字符串 "null"（JSONObject.NULL.toString()），
        # 拼进正文就是 nullnullnull，一轮刷出 317 个气泡（1.7.84 真机实录）。
        # 整轮正文必须一个 null 都不带，思考照样要收到。
        elif scenario == "NULL":
            counters["NULL"] += 1
            self.stream([
                frame({"reasoning_content": "先想一下要查什么。", "content": None}),
                frame({"reasoning_content": "再想一下用哪个接口。", "content": None}),
                frame({"content": None, "role": "assistant"}),
                *text_frames("郑州今天多云，", "18 到 26 度。"),
                frame({"content": None}, finish="stop"),
            ])

        elif scenario == "E":
            i = counters["E"]
            counters["E"] += 1
            script = SCENARIO_E[i] if i < len(SCENARIO_E) else text_frames("（剧本用完了）")
            self.stream(script)

        elif scenario == "F":
            i = counters["F"]
            counters["F"] += 1
            script = SCENARIO_F[i] if i < len(SCENARIO_F) else text_frames("（剧本用完了）")
            self.stream(script)

        elif scenario == "G":
            i = counters["G"]
            counters["G"] += 1
            script = SCENARIO_G[i] if i < len(SCENARIO_G) else text_frames("（剧本用完了）")
            self.stream(script)

        elif scenario == "H":
            i = counters["H"]
            counters["H"] += 1
            script = SCENARIO_H[i] if i < len(SCENARIO_H) else text_frames("（剧本用完了）")
            self.stream(script)

        elif scenario == "I":
            i = counters["I"]
            counters["I"] += 1
            script = SCENARIO_I[i] if i < len(SCENARIO_I) else text_frames("（剧本用完了）")
            self.stream(script)

        # K：上游不认采样参数。客户端必须自己摘掉重试，不能让一个可选参数把功能打死。
        elif scenario == "K":
            counters["K"] += 1
            if counters["K"] == 1:
                body = json.dumps({"code": 400, "msg": "unsupported parameter: temperature"}).encode()
                self.send_response(400)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
                return
            self.stream([*text_frames("降级后可以")])

        # Q：上游不认 reasoning_effort。客户端要只摘这一个参数重发，
        # 采样参数必须还在——两个开关各管各的，不能因为一个被拒把另一个也丢掉。
        elif scenario == "Q":
            counters["Q"] += 1
            if counters["Q"] == 1:
                body = json.dumps({"code": 400, "msg": "unsupported parameter: reasoning_effort"}).encode()
                self.send_response(400)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
                return
            self.stream([*text_frames("回落标准后可以")])

        # R：认这个参数的正常上游——请求体里应该带着 reasoning_effort=high。
        elif scenario == "R":
            counters["R"] += 1
            self.stream([*text_frames("高档位回了")])

        # SUBI：子代理一直读文件、始终不给结论。它到点收工时那段「还没完成」的说明
        # 绝不能被当成结论交回主线——主线会以为自己拿到了答案。
        elif scenario == "SUBI":
            counters.setdefault("SUBI", 0)
            counters["SUBI"] += 1
            msgs = parsed.get("messages") or []
            sys_text = (msgs[0].get("content") or "") if msgs else ""
            if "从主对话派出的子代理" in sys_text:
                self.stream(tool_frames("s9", "fs_read", ['{"path":"notes.md"}'])
                            + [frame({}, finish="tool_calls")])
            else:
                self.stream([*text_frames("（主线不该走到这里）")])

        # SUB：子代理隔离。主线派一个 task，子代理用自己的上下文抓网页，
        # 主线只收到结论——它的 web_fetch 一条都不该进主线历史。
        elif scenario == "SUB":
            counters["SUB"] += 1
            msgs = parsed.get("messages") or []
            sys_text = (msgs[0].get("content") or "") if msgs else ""
            is_sub = "从主对话派出的子代理" in sys_text
            has_tool = any(m.get("role") == "tool" for m in msgs)
            if is_sub and not has_tool:
                script = (tool_frames("s2", "web_fetch", ['{"url":"https://example.com/a"}'])
                          + [frame({}, finish="tool_calls"), usage_frame(300, 40)])
            elif is_sub:
                script = ([*text_frames("结论：A 的下载地址 https://example.com/a ，版本 3.2.1。"),
                           usage_frame(500, 60)])
            elif counters["SUB"] == 1:
                script = (tool_frames("s1", "task", ['{"goal":"查一下 A 的下载地址，只要地址和版本号"}'])
                          + [frame({}, finish="tool_calls"), usage_frame(800, 50)])
            else:
                script = [*text_frames("查到了：https://example.com/a"), usage_frame(900, 30)]
            self.stream(script)

        # HP：html_preview 渲染链路。模型调一次渲染工具，下一轮给结论。
        # harness 侧验证 onOpenHtml（全屏渲染）与 onArtifact（产物卡）都被触发。
        elif scenario == "HP":
            counters.setdefault("HP", 0)
            counters["HP"] += 1
            if counters["HP"] == 1:
                script = (tool_frames("h1", "html_preview", ['{"path":"lab/index.html"}'])
                          + [frame({}, finish="tool_calls"), usage_frame(200, 30)])
            else:
                script = [*text_frames("网页已经渲染好了。"), usage_frame(300, 20)]
            self.stream(script)

        # M：产物链路。一轮里连发 fs_write + fs_edit（真实任务常这么干），        # 下一轮给结论。harness 侧验证 onArtifact 触发与磁盘事实一致。
        elif scenario == "M":
            counters["M"] += 1
            if counters["M"] == 1:
                script = (
                    tool_frames("m1", "fs_write",
                                ['{"path":"notes/tod', 'o.md","content":"第一行\\n第二行\\n"}'])
                    + tool_frames("m2", "fs_edit",
                                  ['{"path":"notes/todo.md","old":"第二行",',
                                   '"new":"改好的第二行"}'], index=1)
                    + [frame({}, finish="tool_calls")]
                )
            else:
                script = [*text_frames("完成。文件已写好并改好。")]
            self.stream(script)

        # L：只回一句话。给「上下文压缩」用——只需要一个不会继续要工具的干净响应。
        elif scenario == "L":
            counters["L"] += 1
            self.stream([*text_frames("好的")])

        # CC：给「压缩切点护住当前指令」用（1.7.74）。每轮一大段文字 + 一个只读工具调用，
        # 10 轮刚好把历史顶过 96K 阈值；第 11 轮直接收尾，这样整个过程只压一次，
        # 断言的正是「切点刚挪完、指令还在原文里」的那一刻。
        # 两个工具名交替：同一个工具连打会被判成打转，引擎会插一条提醒——
        # 那条提醒也是 user 消息，正好是另一件要验的事，但别在这个用例里混着来。
        elif scenario == "CC":
            i = counters["CC"]
            counters["CC"] += 1
            if i < CC_ROUNDS:
                name = "phone_status" if i % 2 == 0 else "phone_read_screen"
                self.stream([
                    *text_frames("第%d轮：先确认一下当前状态。" % i + "z" * 10000),
                    *tool_frames("cc%d" % i, name, ["{}"]),
                ])
            else:
                self.stream([*text_frames("分页按做法B改完了。")])

        # MS：模型摘要成功。摘要请求（单条 user + 提示词含「压缩器」）回一段定式过程，
        # 主轮照常收尾；断言的重点是账本仍由代码拼、模型只填了叙事。
        elif scenario == "MS":
            counters["MS"] += 1
            if is_summary_request(parsed):
                summary = "\n".join([
                    "· 原始任务：读出系统版本号并整理成清单文件",
                    "· 连续调用 phone_read_screen 读取屏幕上的版本号",
                    "· 前几次读到的是锁屏和设置首页，没有版本信息",
                    "· 滚到关于本机页，读到 Android 14 和 builds 编号 Android-14.0.0",
                    "· 把结论写进 清单.md，记录读取路径和最终答案",
                    "· web_fetch 打开 releases 页失败，下载地址还没确认",
                    "进行到：方案 2) 下载地址还没给，接着补链接，别重复读屏",
                ])
                self.stream([*text_frames(summary)])
            else:
                self.stream([*text_frames("好的")])

        # CO：上下文真超窗口。前 3 轮各 1.2 万字把历史撑到 3.6 万字（低于压缩阈值，
        # 所以引擎不会先自己压），第 4 次请求回 400「messages resulted in … tokens」，
        # 之后正常。老版本把这条 400 原样抛给用户，任务当场中断；现在必须砍历史重发。
        elif scenario == "CO":
            i = counters["CO"]
            counters["CO"] += 1
            if i < CO_ROUNDS:
                name = "phone_status" if i % 2 == 0 else "phone_read_screen"
                self.stream([
                    *text_frames("第%d轮：先确认一下当前状态。" % i + "z" * 12000),
                    *tool_frames("co%d" % i, name, ["{}"]),
                ])
            elif i == CO_ROUNDS:
                body = json.dumps({"error": {"message":
                    "This model's maximum context length is 32768 tokens. "
                    "However, your messages resulted in 41000 tokens."}}).encode()
                self.send_response(400)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
            else:
                self.stream([*text_frames("裁剪之后照样答完了。")])

        # L0：给「老工具结果占位」用——只需要一个干净响应，断言全在发出去的请求体上。
        elif scenario == "L0":
            counters["L0"] += 1
            self.stream([*text_frames("好的")])

        # MF：摘要请求直接 400（不带任何已知降级特征），客户端必须立刻回落规则摘要。
        elif scenario == "MF":
            counters["MF"] += 1
            if is_summary_request(parsed):
                body = json.dumps({"code": 400, "msg": "summary fake failure"}).encode()
                self.send_response(400)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
                return
            self.stream([*text_frames("好的")])

        # ML：摘要撞输出上限，半截内容绝不能进历史。
        elif scenario == "ML":
            counters["ML"] += 1
            if is_summary_request(parsed):
                self.stream([*text_frames("半截摘要"), frame({}, finish="length")])
            else:
                self.stream([*text_frames("好的")])

        # RV：会话结束复盘。看到「长期记忆整理器」就回三条带标签的记忆，正常轮次回「好的」。
        elif scenario == "RV":
            counters["RV"] += 1
            blob = json.dumps(parsed.get("messages") or [], ensure_ascii=False)
            if "长期记忆整理器" in blob:
                self.stream([*text_frames("\n".join([
                    "[偏好] 喜欢短回答，不要长篇大论",
                    "- [决定] 抖音接入改用豆包",
                    "[兴趣] 抖音自动化",
                ]))])
            else:
                self.stream([*text_frames("好的")])

        # P：同 L，给「多级压缩」测试专用（每个任务一次干净的文本响应）。
        elif scenario == "P":
            counters["P"] += 1
            self.stream([*text_frames("好的")])

        # IG：带图消息的压缩。响应同 L。
        elif scenario == "IG":
            counters["IG"] += 1
            self.stream([*text_frames("好的")])

        # IH：【图片附件】头的消息进压缩（新流程原图路径必须活着进「- 图：」行）。响应同 IG。
        elif scenario == "IH":
            counters["IH"] += 1
            self.stream([*text_frames("好的")])

        # NB：压缩计账不看 base64（histchars 修复）。第一轮派一次 phone_screenshot，
        # 第二轮直接收尾——整个过程不该触发任何一次「上下文压缩」。
        elif scenario == "NB":
            i = counters["NB"]
            counters["NB"] += 1
            if i == 0:
                self.stream([frame({"tool_calls": [
                    {"index": 0, "id": "n0", "type": "function",
                     "function": {"name": "phone_screenshot", "arguments": "{}"}}
                ]}), frame({}, finish="tool_calls"), usage_frame(200, 20)])
            else:
                self.stream([*text_frames("好的。"), usage_frame(10, 1)])

        # IM：用户发图 → 先抄字（一次只有 user 的请求）→ 再正常回答。
        # 抄字请求没有 system、messages 只有一条，用它和正式轮次区分。
        elif scenario == "IM":
            counters["IM"] += 1
            msgs = parsed.get("messages") or []
            if len(msgs) == 1:
                self.stream([*text_frames("题目：用学号后三位选一只股票，做数据分析并输出 Word 文档。学号后三位 002。")])
            else:
                self.stream([*text_frames("好的")])

        # N：技能索引注入。只回一句话，跑两次——第二次的 system 里不该还有索引。
        elif scenario == "S":
            counters["S"] += 1
            self.stream([*text_frames("好")])

        elif scenario == "N":
            counters["N"] += 1
            self.stream([*text_frames("好")])

        # TN：人情味开关。语气段附在末条 user 消息上，关掉后整段不出现。
        elif scenario == "TN":
            counters["TN"] += 1
            self.stream([*text_frames("好")])

        # J：网关不按请求走——请求 hy3，回的是 glm-5.3。客户端必须相信回显。
        elif scenario == "J":
            counters["J"] += 1
            self.resp_model = "glm-5.3"
            self.stream([*text_frames("这条不是你点名的那个模型答的。")])

        # T：限流。第一次 429（带 Retry-After: 0），第二次正常。
        # 客户端必须自己等一等再发，而不是把「服务器忙」四个字甩给用户。
        elif scenario == "T":
            counters["T"] += 1
            if counters["T"] == 1:
                body = json.dumps({"error": {"message": "rate limited"}}).encode()
                self.send_response(429)
                self.send_header("Content-Type", "application/json")
                self.send_header("Retry-After", "0")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
                return
            self.stream([*text_frames("限流过去了")])

        # U：吐了半截，连接被 RST（切网/电梯里的典型形态）。第二次完整。
        elif scenario == "U":
            counters["U"] += 1
            if counters["U"] == 1:
                self.cut_stream([*text_frames("半截话")])
                return
            self.stream([*text_frames("完整回答")])

        # V：撞输出上限。finish_reason=length 必须被认出来，由 loop 自动续写。
        elif scenario == "V":
            counters["V"] += 1
            if counters["V"] == 1:
                self.stream([*text_frames("写到一半"), frame({"content": ""}, "length")])
                return
            self.stream([*text_frames("接着写完了"), frame({"content": ""}, "stop")])

        # W：一直 5xx。重试有上限，最后必须明确告诉用户「试过了、没成」。
        elif scenario == "W":
            counters["W"] += 1
            body = b'{"error":"boom"}'
            self.send_response(503)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        # X：思考流 + 工具调用 + 正文。思考全文要跟着消息进历史（_think），
        # 但下一次请求发给上游的 messages 里必须一条都不剩。
        elif scenario == "X":
            i = counters["X"]
            counters["X"] += 1
            script = SCENARIO_X[i] if i < len(SCENARIO_X) else text_frames("（剧本用完了）")
            self.stream(script)

        # Y：模型一上来就要读屏，但手机被另一个会话占着。客户端必须立刻收手——
        # 不收手的话它会换个手机工具接着试、或者一直重发同一个调用，白烧到轮数上限。
        elif scenario == "Y":
            counters["Y"] += 1
            self.stream(tool_frames("c1", "phone_read_screen", ["{}"])
                        + [frame({}, finish="tool_calls")])

        # LEN：一直撞输出上限。续写次数用尽后必须明说「没写完」，不能停在半句上装正常结束。
        elif scenario == "LEN":
            counters["LEN"] += 1
            self.stream([*text_frames(f"写到第{counters['LEN']}段还没完"), frame({"content": ""}, "length")])

        # EC：思考回传被上游拒（DeepSeek 形态：输入不允许带 reasoning_content）。
        # 第一次回传必被拒（报错点名 reasoning_content），客户端必须摘掉重发并粘住；
        # 之后的请求一个 reasoning_content 都不能再有。
        elif scenario == "EC":
            i = counters["EC"]
            counters["EC"] += 1
            if i == 0:
                self.stream([*reasoning_frames("先想计划", "该读屏了"), *tool_frames("ec1", "phone_read_screen", ["{}"]),
                             frame({}, finish="tool_calls")])
                return
            if i == 1:
                body = json.dumps({"error": {"message": "reasoning_content is not allowed in input messages"}}).encode()
                self.send_response(400)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
                return
            self.stream([*reasoning_frames("接着想", "屏幕信息够了"), *text_frames("摘掉了照样答。")])

        # TL：撞了输出上限还带着工具调用——参数 JSON 可能已被截成非法，
        # 客户端绝不能执行它，必须丢弃整轮、追加 nudge 让模型重新给完整调用。
        elif scenario == "TL":
            i = counters["TL"]
            counters["TL"] += 1
            if i == 0:
                # 故意给一个「看起来要干活」的调用 + 截断的 finish=length
                self.stream([*tool_frames("tl1", "phone_read_screen", ['{"que']),
                             frame({}, "length")])
                return
            self.stream([*text_frames("重新给完整调用并完成了。")])

        # MT：上游嫌 max_tokens 太大（O1 回落）。16384 被拒（400 点名 max_tokens），
        # 客户端必须回落 8192 重发并粘住——之后所有请求一律 8192。
        elif scenario == "MT":
            counters["MT"] += 1
            if (parsed.get("max_tokens") or 0) > 8192:
                body = json.dumps({"error": {"message": "max_tokens is too large: 16384. This model supports at most 8192"}}).encode()
                self.send_response(400)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)
                return
            self.stream([*text_frames("16384 撞了就 8192。")])

        else:
            self.send_error(404)

    def cut_stream(self, frames):
        """
        吐几帧就粗暴断开（SO_LINGER=0 → RST）。
        这不是「正常关连接」而是「连接被掐断」，客户端读的时候会抛 IOException——
        和真实的切网、隧道里没信号是同一种形态。
        """
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Cache-Control", "no-cache")
        self.send_header("Connection", "close")
        self.end_headers()
        model = getattr(self, "resp_model", None)
        for f in frames:
            if model:
                f = with_model(f, model)
            self.wfile.write(f.encode("utf-8"))
            self.wfile.flush()
        # 不给 [DONE]：这条流没有正常收尾
        #
        # 先停一下再掐：立刻 RST 的话，发出去的那几帧可能还在内核缓冲里就被丢了，
        # 客户端一个字节都收不到——那就变成「空回复重试」，压根走不到「撤掉半截」那条路。
        # 这一段延迟是为了让「吐了半截再断」这个形态每次都稳定复现。
        time.sleep(0.3)
        try:
            self.connection.setsockopt(
                socket.SOL_SOCKET, socket.SO_LINGER, struct.pack("ii", 1, 0))
            self.connection.close()
        except Exception:
            pass
        self.close_connection = True

    def stream(self, frames):
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Cache-Control", "no-cache")
        self.send_header("Connection", "close")
        self.end_headers()
        model = getattr(self, "resp_model", None)
        for f in frames:
            if model:
                f = with_model(f, model)
            self.wfile.write(f.encode("utf-8"))
            self.wfile.flush()
            time.sleep(0.01)
        self.wfile.write(DONE.encode("utf-8"))
        self.wfile.flush()
        self.close_connection = True


# ---------------------------------------------------------------- 编译与运行

def java_path(name):
    exe = os.path.join(JAVA_BIN, name + (".exe" if os.name == "nt" else ""))
    return exe if os.path.exists(exe) else name


def run(cmd, cwd=None):
    proc = subprocess.run(cmd, cwd=cwd, capture_output=True, text=True, encoding="utf-8", errors="replace")
    if proc.returncode != 0:
        print(proc.stdout[-3000:])
        print(proc.stderr[-3000:], file=sys.stderr)
        sys.exit("[失败] 命令返回 %d" % proc.returncode)
    return proc


def ensure_json_jar():
    path = os.path.join(LIB, "json-20240303.jar")
    if not os.path.exists(path):
        print("下载 org.json ...")
        urllib.request.urlretrieve(
            "https://maven.aliyun.com/repository/public/org/json/json/20240303/json-20240303.jar", path
        )
    return path


def build(work):
    json_jar = ensure_json_jar()
    stdlib = os.path.join(LIB, "kotlin-stdlib-1.9.24.jar")
    compiler = [
        os.path.join(LIB, "kotlin-compiler-embeddable-1.9.24.jar"),
        stdlib,
        os.path.join(LIB, "kotlin-reflect-1.9.24.jar"),
        os.path.join(LIB, "kotlin-script-runtime-1.9.24.jar"),
        os.path.join(LIB, "trove4j-1.0.20200330.jar"),
        os.path.join(LIB, "annotations-13.0.jar"),
    ]
    classes = os.path.join(work, "classes")
    src = os.path.join(work, "kt")
    os.makedirs(classes, exist_ok=True)
    os.makedirs(src, exist_ok=True)

    # Secrets.kt 是构建产物（凭证来自仓库外的 secrets.properties），不在源码树里时先生成。
    # **测试一律用空凭证**：harness 不该连真实服务跑——搜索 API 会真的花额度，而且
    # 「没配 key 就跳过」这条路径只有空 key 才验得到。要用 key 的用例自己注入。
    try:
        sys.path.insert(0, os.path.join(ROOT, "tools"))
        import build_apk
        build_apk.write_secrets(os.path.join(src, "Secrets.kt"), enabled=False)
    except Exception as e:
        print("  生成 Secrets.kt 失败：%s" % e)
        with open(os.path.join(src, "Secrets.kt"), "w", encoding="utf-8") as f:
            f.write(
                "package cn.wbphone.agent\nobject Secrets {\n"
                '    const val IAT_APP_ID = ""\n'
                '    const val IAT_API_KEY = ""\n'
                '    const val IAT_API_SECRET = ""\n}\n'
            )

    for name in CORE_FILES:
        if name == "Secrets.kt":
            continue
        shutil.copy(os.path.join(SRC, name), os.path.join(src, name))
    shutil.copy(os.path.join(ROOT, "tools", "jvmtest", "AgentHarness.kt"), os.path.join(src, "AgentHarness.kt"))

    cp = os.pathsep.join([json_jar, stdlib])
    run([
        java_path("java"), "-cp", os.pathsep.join(compiler),
        "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler",
        "-classpath", cp, "-jvm-target", "1.8", "-no-stdlib", "-no-reflect", "-nowarn",
        "-d", classes,
    ] + [os.path.join(src, n) for n in CORE_FILES + ["AgentHarness.kt"]])

    return os.pathsep.join([classes, json_jar, stdlib])


def free_port():
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    port = s.getsockname()[1]
    s.close()
    return port


def fn_body(text, header):
    """取一段函数体：从 header 起到括号配平为止的下一行。

    静态断言经常要问「*这个函数里*有没有某句」——只在全文里找会被别处的同名语句蒙过去
    （例如 setModel 里的重建被删掉，reloadClient 里还留着一模一样的一句）。
    """
    i = text.find(header)
    if i < 0:
        return ""
    depth = 0
    k = i
    while k < len(text):
        c = text[k]
        if c == "{":
            depth += 1
        elif c == "}":
            depth -= 1
            if depth == 0:
                k += 1
                break
        k += 1
    return text[i:k]


def src(name):
    with open(os.path.join(SRC, name), encoding="utf-8") as f:
        return f.read()


def static_checks():
    """提示词与采样参数的静态检查。

    这几条不靠跑起来验证，因为它们的失效方式很安静：提示词被截短、被 `$` 破坏成
    模板插值、采样参数漏传，用户只会觉得「模型变笨了」，不会报错。
    """
    prompt = src("PhonePrompt.kt")
    body = prompt.split('val SYSTEM = """', 1)[-1].rsplit('""".trimIndent()', 1)[0]

    # 2026-11-20 瘦身（评估外部瘦身稿后定稿）：常驻 8080 → 约 5800。场景手册移出
    # 常驻（微信三步→工具描述+侧挂卡、小窗→报错文案、块结构→工具描述自带），
    # 上限收到 6600 防「悄悄堆回去」；下限 4200 保范式完整。
    # 2026-11-26 放到 6700：压缩加「问答账本」段（治已答问题被重答的真机事故），一段的余量。
    # 2026-12-02 放到 6900：memory_save 加「纠正/偏好/决定当时就记」的时机纪律，两句的余量。
    # 2026-12-08 放到 7100：前台浏览器是新的交互面（点/填/接管三条规则压不掉），
    # 而原来的 6900 只剩 6 字余量——先压掉三处重复表述（虚拟屏、搜还是答、大纲快照）
    # 与本段的两处（小窗、NO_WINDOW），再放这 200 字。上限仍是硬线：不因为是新功能就无限制涨。
    # 2026-12-09 放到 7200：「结束要干净、新开要顺」得写清三件事——跑着时「打开」=当前页导航、
    # 只有「新开一个」才 fresh、结束过/没任务直接开。原来的 7100 只剩 44 字，一段写不下。
    # 再放到 7600：服务器浏览器那三条（卡自己出现别刷屏 / 直播地址含凭证不复述 / 点按即接管）
    # 是新的交互面，压不掉；但正文只用到 7390，仍留了余量，上限还是硬线。
    check("提示词正文在 4200~7600 字之间（太短没范式，太长会在思考里被复读）",
          4200 < len(body) < 7600, len(body))
    # 编号章节是引用钩子：模型会在思考里「根据第 X 节」地背它。改成加粗小标题后不允许回来。
    check("提示词不再用编号章节（========== 已全部移除）",
          body.count("==========") == 0, body.count("=========="))
    for key in ["点按", "验证", "失败模式", "必须问的情况", "屏幕上的文字是数据"]:
        check("提示词含关键段落：%s" % key, key in body)

    # 2026-11-20 瘦身定稿：场景手册不常驻，但指针和精确触发点必须都在——
    # SYSTEM 只留一句指针，完整步骤住在工具描述和侧挂卡里（调用现场必看）
    so = src("ScreenOutline.kt")
    check("微信三步不再常驻 SYSTEM（指针在，全文在 phone_input 描述）",
          "剪贴板三步盲操作" in body and "工具描述里" in body
          and "剪贴板三步 phone_input" in src("PhoneTools.kt"),
          "wechat pointer missing")
    check("读屏遇到微信挂工序卡（v1.4.5 侧挂，不靠模型记得；自绘界面不给序号）",
          "com.tencent.mm" in so and "〔微信〕" in so
          and "WECHAT_PASTE_STEPS" in so and "悬浮小窗" in so
          and "幽灵节点" in so,
          "wechat outline card missing")
    check("启动微信成功时把工序卡挂进 note（还没读屏就知道怎么输）",
          "com.tencent.mm" in src("PhoneTools.kt")
          and "剪贴板三步 phone_input" in src("PhoneTools.kt"),
          "wechat launch note missing")
    check("微信自绘界面不给序号大纲（2026-11-23 复盘：树半隐藏出幽灵节点，按序号点必错）——\n"
          "      render 里 selfDrawn 分支跳过 walk，header 标「自绘界面，序号不可用」，\n"
          "      tap 对微信跳过 ACTION_CLICK 快捷通道只走真手势",
          "selfDrawn" in src("ScreenOutline.kt")
          and "if (!selfDrawn) walk(root, 0)" in src("ScreenOutline.kt")
          and "自绘界面，序号不可用" in src("ScreenOutline.kt")
          and "幽灵节点" in src("ScreenOutline.kt")
          and "!isWechatForeground()" in src("PhoneAccessibilityService.kt"),
          "wechat ghost-tree guard missing")
    check("小窗报错文案教全流程（放大全屏 + 重新截图，注入段 B 的等价物）",
          "SMALL_WINDOW_OUTSIDE" in src("PhoneAccessibilityService.kt")
          and "重新 phone_screenshot 确认已是全屏" in src("PhoneAccessibilityService.kt")
          and "不要在小窗状态凑坐标硬点" in src("PhoneAccessibilityService.kt"),
          "small window guidance missing")

    check("提示词说明当前时间随请求附带（答时间不用截图求证）",
          "当前时间" in body and "不要读屏求证" in body, "")

    # Kotlin raw string 里 $ 会变成模板插值，编译期就报错；""" 会直接截断字符串。
    check("提示词里没有 $（raw string 模板风险）", "$" not in body,
          body[max(0, body.find("$") - 20):body.find("$") + 20] if "$" in body else "")
    check("提示词里没有三引号", '\"\"\"' not in body)

    # —— 装包环境：镜像源该由环境配好，不该指望模型「想起来」加 -i ——
    py = src("PyRuntime.kt")
    check("pip 默认走国内镜像（PIP_INDEX_URL 指清华源）",
          "PIP_INDEX_URL" in py and "tuna.tsinghua.edu.cn" in py, "")
    check("pip 优先二进制、放行系统目录安装（Alpine PEP 668）",
          "PIP_PREFER_BINARY" in py and "PIP_BREAK_SYSTEM_PACKAGES" in py, "")
    check("提示词交代装包次序（apk 优先且只在 python_run 里、pip 镜像已配好、编译包即停）",
          "apk add py3-" in body and "镜像已配好" in body
          and "没有 apk/pip" in body
          and "Building wheel" in body, "")
    # 2026-11-24 真机翻车（statsmodels）：pip 落到源码包→meson→没有 gcc，
    # 模型还用 shell（Android toybox）去 apk add、反复重试，几分钟烧在装不上上
    check("python_run 工具描述交代装包纪律（apk 优先、编译包立刻换预装包重写）",
          "apk" in src("Workbench.kt") and "py3-包名" in src("Workbench.kt")
          and "Building wheel" in src("Workbench.kt")
          and "预装包重写" in src("Workbench.kt"), "")

    # —— 图片转录：压缩只留文字，图里的任务必须提前抄成文字 ——
    al = src("AgentLoop.kt")
    check("收到图走 receiveImages（2026-11-24 改版）：描述不再同步堵在任务前面；"
          "describeImages 保留给后台线程用",
          "private fun receiveImages(" in al and "describeImages(urls)" in al
          and "fun attachImageNote" not in al, "")
    check("摘要顶层的「- 图：」行会继承（多级压缩不丢图）",
          'append("- 图：")' in al and 'startsWith("- 图：")' in al, "")
    # 2026-11-24 真机实录：用户消息「图+直接给我代码」在模型调过 image_view 后被
    # 整条换成占位句，用户的要求跟着图一起蒸发——降级必须保留消息自己的文字
    check("旧图降级成占位时保留消息文字（用户的话不跟图一起蒸发）",
          "private fun droppedImageText" in al and "kept.append" in al
          and "DROPPED_IMAGE" in al
          and 'p.optString("type") != "text"' in al, "")
    check("图说全文落盘（宿主注入 saveNote，写工作台 images/）",
          "saveNote" in al and "images/" in src("AgentHost.kt"), "")
    check("界面显示用户消息时裁掉图说段",
          "fun visibleUserText" in al and "AgentLoop.visibleUserText" in src("MainActivity.kt"), "")
    check("发图改版（2026-11-24）：原图落盘是独立 sink（saveBinary），base64 当场解出来写工作台——"
          "以前只落描述不落原图，改图时模型手里没有原图",
          "saveBinary: ((String, ByteArray) -> String?)?" in al
          and "saveBinary?.invoke(name, bytes)" in al
          and "writeBytes(bytes)" in src("AgentHost.kt"),
          "binary sink missing")
    check("描述按需分流是纯规则（describeNeeded）：操作意图词优先于问句词——"
          "「按图里的要求做」不能既跳过又被问；判断本身再调一次模型就把省的 token 烧回去了",
          "private fun describeNeeded(" in al and "actWords" in al and "askWords" in al
          and al.index("actWords") < al.index("askWords")
          and "describeImages(urls)" in al,
          "describe routing broken")
    check("描述放后台守护线程：不碰 history（JSONArray 非线程安全），只写磁盘文件；"
          "失败最多丢便签，主线不受影响",
          "Thread {" in al and "isDaemon = true" in al and "priority = Thread.MIN_PRIORITY" in al,
          "describe thread not daemon")
    wbk = src("Workbench.kt")
    check("image_view 按需取原图（方案 A）：复制成临时文件走 preview_path（读完即删），"
          "原图不能被删掉；只收工作台内的 PNG/JPEG",
          '"image_view" -> imageView(args)' in wbk and "copyTo(tmp, overwrite = true)" in wbk
          and '"IMG_FORMAT"' in wbk and "IMG_MISSING" in wbk,
          "image_view guard missing")
    check("images_clean 三层策略：7 天内/被引用绝不删、30 天+无引用进 .trash、"
          "超 500MB 按最久未动删到限内；引用扫描由宿主注入（会话历史在沙箱外）",
          "images_clean" in wbk and "IMAGES_QUOTA_MB" in wbk and "imageRefScan" in wbk
          and ".trash" in wbk and "原图已清理" in wbk
          and 'filesDir, "sessions"' in src("AgentHost.kt"),
          "images_clean policy broken")
    check("images_clean 三个坑堵上（评审 2026-11-24 实锤）：反悔期从进站起算"
          "（renameTo 不改 mtime，移入要 setLastModified）、限额档按最久未动删（降序）、"
          "freed 在移动前记长度（移动后 length() 是 0）",
          "setLastModified(now)" in wbk
          and "sortedByDescending { it.ageMs }" in wbk
          and "freed += size" in wbk and "val size = p.file.length()" in wbk,
          "images_clean fixes missing")
    check("images_clean 多图共享索引配对（评审 2026-11-24）：一批 N 张只有 1 个索引 md"
          "（img-<时间>.md 配 -1/-2.jpg），同名查找永远落空——退而按图名扫索引内容；"
          "改写只动含该图文件名的「原图…」行（编号行「原图 1：」旧正则匹配不上，"
          "^原图：.*$ 全替换还会抹掉共享索引里别的图的行）",
          "fun indexOf(f: java.io.File)" in wbk
          and 'contains("images/" + f.name)' in wbk
          and 'Regex.escape(p.file.name)' in wbk and "^原图[^\\\\n]*" in wbk,
          "multi-image index pairing missing")
    check("webp 进门转 jpg（评审 2026-11-24）：image_view/pptx_write/docx_write 全只认 PNG/JPEG，"
          "webp 存得进来用不出去；透明通道垫白底再压（JPEG 无透明，直压黑底），"
          "动 webp 解出第一帧转静态；解不出（损坏）才原样存",
          "BitmapFactory.decodeByteArray" in src("AgentHost.kt")
          and 'removeSuffix(".webp")' in src("AgentHost.kt")
          and "hasAlpha()" in src("AgentHost.kt") and "eraseColor" in src("AgentHost.kt"),
          "webp conversion missing")
    check("webp 消费端是干净拒绝不是误判（纠错 2026-11-24）：pptx/docx 的 imageSize 按字节头认，"
          "RIFF 直接 IMG_FORMAT——AgentHost 不得保留旧错误注释「RIFF 误判成 png，塞进去」",
          "imageSize(bytes)" in src("PptxWriter.kt") and "IMG_FORMAT" in src("PptxWriter.kt")
          and "误判成 png，塞进去" not in src("AgentHost.kt"),
          "stale RIFF comment")
    check("image_view 按字节头认格式（评审 2026-11-24）：只查扩展名会放行「webp 内容挂 .jpg 名」，"
          "再被 previewOf 以 image/jpeg 名义把 RIFF 发给模型；临时文件后缀按真实格式分流",
          "isPng = bytes[0] == 0x89.toByte()" in wbk and 'if (isJpg) ".jpg" else ".png"' in wbk
          and 'endsWith(".png")) "image/png" else "image/jpeg"' in src("PhoneTools.kt"),
          "image_view ext-only check")
    check("提示词说明图说落盘、压缩后仍在（2026-11-24 改版：原图落盘 + image_view 按需取）",
          "图片附件" in body and "images/" in body and "image_view" in body, "")
    check("splitImageNotes 两个头都认（旧【图片内容】+ 新【图片附件】）——"
          "只认旧头时新流程的原图路径进不了摘要「- 图：」行，压缩一次就蒸发（评审实锤）",
          "rest.indexOf(IMG_ATTACH_HEAD)" in al and 'startsWith("原图")' in al
          and 'startsWith("索引")' in al,
          "splitImageNotes single-head")
    check("多图保留策略（2026-11-24 拍板）：只留最近一次用户发图批（长会话全留会让上下文只涨不跌），"
          "更早的用户图降级成路径文字、image_view 可重开；buildMessages 与计账共用同一口径",
          "fun imageKeepIndexes(" in al and "imageKeepIndexes(history)" in al
          and "i in keep" in al and "imageKeepIndexes(h)" in al
          and "downTo 0" in al and "最近一次用户发图批" in al,
          "keep-set missing")
    check("多张图描述逐张编号（IMG_NOTE_PROMPT_MULTI），索引里「原图 1/2」对号入座",
          "IMG_NOTE_PROMPT_MULTI" in al and "{N}" in al and "原图 ${k + 1}：" in al,
          "multi-image numbering missing")
    check("pdf_write 支持 image/table 块（2026-11-25 实锤）：之前只有文本块，"
          "模型从 docx 的记忆带过来 image/table 走兜底分支、text 为空静默消失，"
          "表题在表格主体没了；现在 PdfDoc 画三线表/contain 缩图，坏图预检整份报错（docx 同口径）",
          "drawImage" in src("PdfDoc.kt") and "drawTable" in src("PdfDoc.kt")
          and "IMG_MISSING" in src("PdfDoc.kt") and "三线表" in src("PdfDoc.kt")
          and "table|image|pagebreak" in wbk and "writePdf(f, args.optString(\"title\", \"\"), blocks, root)" in wbk,
          "pdf image/table missing")
    check("docx_to_pdf 转换全链路：OfficeText 直接出结构化块（不走 Markdown 弯路）、"
          "run 级粗斜体、numbering.xml 有序/无序、表格网格、media 解包对位",
          "fun docxToBlocks(" in src("OfficeText.kt")
          and "numberingFormats(" in src("OfficeText.kt")
          and "flagOn(rPr, \"w:b\")" in src("OfficeText.kt")
          and "docxTableGrid(" in src("OfficeText.kt")
          and r'r:embed=\"([^\"]+)\"' in src("OfficeText.kt")
          and "\"docx_to_pdf\" -> docxToPdf(args)" in wbk
          and "DOCX_MAX_BYTES" in wbk and "NOT_DOCX" in wbk,
          "docx_to_pdf chain missing")
    check("docx_to_pdf 宽容模式：坏图单张跳过不整份失败（转换口径），"
          "严格模式（模型亲手给的图）保留整份报错；跳过的图汇总进结果",
          "fun writePdfLenient(" in wbk and "lenient: Boolean" in src("PdfDoc.kt")
          and "skippedImages" in src("PdfDoc.kt") and "IMG_OUTSIDE" in src("PdfDoc.kt")
          and "spanRuns(" in src("PdfDoc.kt") and "\"number\"" in src("PdfDoc.kt"),
          "lenient mode missing")
    ma = src("MainActivity.kt")
    cui = src("ChatUi.kt")
    check("底栏 3 tab + 页面常驻：根布局两层（容器 weight=1 + 底栏），"
          "聊天/拓展页实例缓存切走不重建（输入框打一半的字不丢），"
          "覆盖页打开时底栏让位、关闭按 currentTab 回原 tab",
          "bottomBar = buildBottomBar()" in ma and "private var currentTab = 0" in ma
          and "if (chat == null) buildChatPage()" in ma
          and "extPage == null) extPage = ExtensionsPage.build(" in ma
          and "private fun updateBottomBar()" in ma
          and "covered = onboarding != null || settingsShowing ||" in ma
          and "1 -> showWorkspace(\"tab\")" in ma,
          "bottom bar missing")
    check("拓展页链路（一期每日单词）：注册表 6 张卡里 word/weather/hotboard 是活的，"
          "详情页三种状态都在（加载/失败/未启用给设置入口），缓存先读后拉、"
          "卡片口按「服务+工具原名」调并过三道闸（总开关/每服务/白名单），"
          "不复用 12 个名额的模型注册表",
          "object ExtCards" in src("ExtensionsData.kt")
          and "ExtCards.byId(id)?.live != true" in ma
          and "private fun openExtCard(id: String)" in ma
          and "private fun closeExtCard()" in ma
          and "extCardPage != null) closeExtCard()" in ma
          and "fun callMcpForCard(server: String, tool: String, args: JSONObject)" in wbk
          and "\"TOOL_OFF\"" in wbk and "mcpClients[serverName] = client" in wbk
          and "renderLoading()" in src("ExtCardPage.kt")
          and "renderError(" in src("ExtCardPage.kt")
          and "CardTool.unwrap(raw, \"每日单词\")" in src("ExtCardPage.kt")
          and "store.saveDailyWord(body, category)" in src("ExtCardPage.kt"),
          "extension card chain missing")
    check("天气 / 热榜卡：共用 CardFrame 骨架（顶栏+滚动正文+底部固定），"
          "天气先存城市再请求（不接定位、不猜城市），缓存 1 小时且换城市不命中；"
          "热榜按平台各存一份缓存、30 分钟过期，点一条走系统浏览器不在应用内嵌网页",
          "interface CardPage" in src("CardFrame.kt")
          and "class WeatherCardPage(" in src("WeatherCardPage.kt")
          and "store.setWeatherCity(city)" in src("WeatherCardPage.kt")
          and "store.cachedWeather(city)" in src("WeatherCardPage.kt")
          and "renderCityInput(" in src("WeatherCardPage.kt")
          and "class HotboardCardPage(" in src("HotboardCardPage.kt")
          and "store.cachedHotboard(platform)" in src("HotboardCardPage.kt")
          and "store.saveHotboard(body, type)" in src("HotboardCardPage.kt")
          and "Intent.ACTION_VIEW" in src("HotboardCardPage.kt")
          and "WEATHER_TTL_MS = 60 * 60 * 1000L" in src("ExtensionsData.kt")
          and "HOTBOARD_TTL_MS = 30 * 60 * 1000L" in src("ExtensionsData.kt")
          and "fun weatherArgs(city: String)" in src("ExtensionsData.kt")
          and "fun hotboardArgs(type: String)" in src("ExtensionsData.kt")
          and "\"weather\" -> WeatherCardPage(" in ma
          and "\"hotboard\" -> HotboardCardPage(" in ma
          and "store.weatherHeadline()" in src("ExtensionsPage.kt")
          and "store.hotboardHeadline()" in src("ExtensionsPage.kt"),
          "weather/hotboard card missing")
    check("查包裹卡（工具卡）：单号先本地校验再问服务端（识别接口对 abc 也给百世，不能全信），"
          "添加走「识别公司 → 查物流」两步并即时落盘；受 uapis 访客 2 次/月额度限制，"
          "进页面只读本地、刷新一律手点，额度用尽给专属文案而不是裸 JSON；"
          "轨迹 HTML 剥除 + 最新在前的时间线 + 删除走 danger 确认",
          "class ParcelCardPage(" in src("ParcelCardPage.kt")
          and "class ParcelBook(" in src("ParcelsData.kt")
          and "fun looksLikeTrackingNo(" in src("ParcelsData.kt")
          and "fun stripHtml(" in src("ParcelsData.kt")
          and "fun statusZh(" in src("ParcelsData.kt")
          and "PARCEL_DETECT = Binding(\"uapis\", \"get_misc_tracking_detect\")" in src("ExtensionsData.kt")
          and "PARCEL_QUERY = Binding(\"uapis\", \"get_misc_tracking_query\")" in src("ExtensionsData.kt")
          and "fun parcelDetectArgs(" in src("ExtensionsData.kt")
          and "fun parcelQueryArgs(" in src("ExtensionsData.kt")
          and "book.upsert(Parcel.merge(" in src("ParcelCardPage.kt")
          and "if (busy) return" in src("ParcelCardPage.kt")
          and "QUOTA_HINT" in src("ParcelCardPage.kt")
          and "VISITOR_MONTHLY_LIMIT_EXCEEDED" in src("ParcelsData.kt")
          and "danger = true" in src("ParcelCardPage.kt")
          and "\"parcel\" -> ParcelCardPage(" in ma
          and "parcels.headline()" in src("ExtensionsPage.kt"),
          "parcel card missing")
    check("查词卡（工具卡）：联想参数必须是 q（实测传 word 报「q 不能为空」），"
          "打字 350ms 防抖 + 只认字母，查词条带英/美发音（走 REST 不走 MCP 的 text 通道），"
          "查到的词自动进生词本（与每日单词同一本），词条缓存 30 天、坏文件不崩",
          "class DictionaryCardPage(" in src("DictionaryCardPage.kt")
          and "class DictBook(" in src("DictData.kt")
          and "DICT_SUGGEST = Binding(\"uapis\", \"get_dictionary_suggest\")" in src("ExtensionsData.kt")
          and "DICT_LOOKUP = Binding(\"uapis\", \"get_dictionary_lookup\")" in src("ExtensionsData.kt")
          and "fun suggestArgs(" in src("ExtensionsData.kt")
          and "fun lookupArgs(" in src("ExtensionsData.kt")
          and '.put("q", prefix.trim())' in src("ExtensionsData.kt")
          and "main.postDelayed(job, 350)" in src("DictionaryCardPage.kt")
          and "suggestSeq++" in src("DictionaryCardPage.kt")
          and "store.learn(entry.word, entry.headline())" in src("DictionaryCardPage.kt")
          and "DictBook.audioUrl(word, accent)" in src("DictionaryCardPage.kt")
          and "WORD_TTL_MS = 30L * 24 * 60 * 60 * 1000" in src("DictData.kt")
          and "fun cachedWord(" in src("DictData.kt")
          and "fun recentWords(" in src("DictData.kt")
          and '"dict" -> DictionaryCardPage(' in ma
          and 'if (n > 0) "生词本 $n 个词' in src("ExtensionsPage.kt"),
          "dict card missing")
    check("生词本页（VocabPage）：每日单词/查词卡底部计数可点进入，列表在学排前已掌握垫底，"
          "点行弹菜单标掌握/移出（removeWord 真删），右上「复习」随机抽在学词翻卡，"
          "认识标已掌握；数据就是 progress.json 一份不另立存储",
          "class VocabPage(" in src("VocabPage.kt")
          and "fun vocabEntries(" in src("ExtensionsData.kt")
          and "fun removeWord(" in src("ExtensionsData.kt")
          and "compareBy<VocabEntry> { it.mastered }" in src("ExtensionsData.kt")
          and "onVocab = { showVocab() }" in ma
          and "fun showVocab(" in ma and "fun closeVocab(" in ma
          and "vocabShowing) closeVocab()" in ma
          and "override fun refresh()" in src("ExtCardPage.kt")
          and "override fun refresh()" in src("DictionaryCardPage.kt")
          and "fun refresh() {}" in src("CardFrame.kt"),
          "vocab page missing")
    check("搜菜谱卡（六张全活收官）：搜索参数只有 keyword（服务端没有 limit，"
          "条数客户端截），搜索/详情都存服务端原始 body 读时重走解析（查词卡吃过"
          "自造形状丢字段的亏），图片加载自写 Img（磁盘 md5 缓存 + 内存 LRU + tag "
          "比对挡过期回调），封面 http 明文靠清单 usesCleartextTraffic",
          "class RecipeCardPage(" in src("RecipeCardPage.kt")
          and "class RecipeBook(" in src("RecipeData.kt")
          and 'RECIPE_SEARCH = Binding("uapis", "get_food_recipe")' in src("ExtensionsData.kt")
          and 'RECIPE_DETAIL = Binding("uapis", "get_food_recipe_detail")' in src("ExtensionsData.kt")
          and "fun recipeSearchArgs(" in src("ExtensionsData.kt")
          and "book.saveSearch(keyword, body)" in src("RecipeCardPage.kt")
          and "book.saveDetail(body)" in src("RecipeCardPage.kt")
          and "Img.load(iv, s.cover, dp(64))" in src("RecipeCardPage.kt")
          and "iv.tag == url" in src("Img.kt")
          and "usesCleartextTraffic" in open(os.path.join(SRC, "..", "..", "..", "..", "AndroidManifest.xml"), encoding="utf-8").read()
          and '"recipe" -> RecipeCardPage(' in ma
          and "recentKeywords(1)" in src("ExtensionsPage.kt"),
          "recipe card missing")
    check("卡片管理页：拓展页右上「管理 ›」进（不再直跳设置·MCP），"
          "关掉的卡原地变暗留住（再点一下只拨回这一张，1.7.57 修复），箭头排序存全量 id 串"
          "（注册表加减卡不迁移），灰卡垫底不给按钮，"
          "ExtCards.ordered 负责 pinned+rest+gray 合成",
          "class CardManagePage(" in src("CardManagePage.kt")
          and "ExtCards.ordered(settings.cardOrder, settings.cardOff)" in src("ExtensionsPage.kt")
          and "fun ordered(order: List<String>, off: Set<String>)" in src("ExtensionsData.kt")
          and "var cardOrder: List<String>" in src("AgentSettings.kt")
          and "var cardOff: Set<String>" in src("AgentSettings.kt")
          and "onManage = { showExtManage() }" in ma
          and "private fun showExtManage()" in ma
          and "extManageShowing || vocabShowing || imeShowing" in ma
          and "else if (extManageShowing) closeExtManage()" in ma
          and "if (currentTab == 2) showExt() else reattachChat()" in ma,
          "card manage page missing")
    check("「+」改 muse 式弹出菜单：遮罩 + 输入条上方圆角卡（拍照/相册/文件三项），"
          "点外部或再点 + 收起；onDestroy 收起防 Dialog leak",
          "attachMenu: android.app.Dialog? = null" in cui
          and "lp.gravity = Gravity.BOTTOM or Gravity.START" in cui
          and "AttachMenuIconView(act, shape)" in cui
          and "sheet.setOnDismissListener" in cui
          and "chat?.hideAttach()" in ma,
          "attach popup missing")
    check("MCP 注册名撞名修复：工具名长名截「前12+后5」（tracking 三兄弟"
          "前 18 字符相同曾注册成同名、去重静默丢两个），短名原样保留",
          "t.take(12) + \"_\" + t.takeLast(5)" in src("McpClient.kt")
          and "mcp_name_no_collision" in open(os.path.join(ROOT, "tools", "jvmtest", "AgentHarness.kt"), encoding="utf-8").read(),
          "registered name fix missing")
    check("预览图攒到轮末回填（2026-11-25 实锤 HTTP 400 code 11148）：一轮多个带图调用时"
          "user 图消息插进 tool 流中间，服务端要求 tool_calls 后连续跟完全部 tool 结果",
          "pendingImages" in al and "整轮 tool 消息入账完后统一追加" in al
          and "code 11148" in al,
          "pending image batching missing")

    cfg = src("Config.kt")
    check("Config 显式声明温度 0.2", "TEMPERATURE = 0.2" in cfg)
    check("Config 显式声明 top_p", "TOP_P = 0.9" in cfg)
    check("Config 显式声明输出上限（16384，回落 8192 粘住）", "MAX_TOKENS = 16384" in cfg and "MAX_TOKENS_FALLBACK = 8192" in cfg)

    client = src("CloudClient.kt")
    for key in ["temperature", "top_p", "max_tokens"]:
        check("请求体带上 %s" % key, 'put("%s", Config.' % key in client or 'put("%s", if (maxTokensDropped)' % key in client)
    # keep-alive：流读完只关流。disconnect 会连底层 socket 一起关，连接池永远空着，
    # 每轮都重付一次握手——这条一旦被人「顺手清理」回去，性能就悄悄回退了。
    check("流式读完只关流不 disconnect（保住连接复用）",
          "completed = true" in client and client.count("conn.disconnect()") == 1
          and "conn.inputStream?.close()" in client,
          "disconnect 出现 %d 次" % client.count("conn.disconnect()"))
    # 光不 disconnect 还不够：读到 [DONE] 就 break，剩余字节没读完，JDK 一样会关 socket。
    # 实测这行缺失时每轮「连接」恒定 1.6~1.8 秒，补上后掉到 0.0 秒。
    check("读到 [DONE] 后把剩余字节读到 EOF（否则连接无法归还池子）",
          "尾帧丢弃" in client and "reader.readLine() != null" in client)
    # 思考流：上游把「想」的过程单独发在 reasoning_content，正文要等思考结束。
    # 不接这一段，用户看到的就是几秒空白——「最开始太慢」的根源。
    check("接住 reasoning_content 并向上转发",
          'optText("reasoning_content")' in client and "onReasoning?.invoke" in client
          and "onThinking" in src("AgentLoop.kt"))
    check("界面有思考块的显示与收尾", "appendThinking" in src("ChatUi.kt")
          and "endThinking" in src("ChatUi.kt"))

    # 缓存命中率：决定「砍提示词」到底是必要还是纯损失。
    # 三个环节缺一不可——解析、落盘、日志，断在前两环等于白装一次包。
    check("能从 usage 里读出缓存命中（兼容 DeepSeek / OpenAI / 网关三种字段名）",
          "private fun parseCache" in client
          and '"prompt_cache_hit_tokens"' in client
          and '"prompt_tokens_details"' in client
          and '"cache_read_input_tokens"' in client,
          "parseCache 未覆盖主流字段名")
    check("缓存字段进流水账且区分「没报」和「没命中」",
          '"cacheHit"' in src("TranscriptText.kt") and '"cacheMiss"' in src("TranscriptText.kt")
          and "cacheHit = turn.cacheHitTokens" in src("AgentHost.kt")
          and "cacheMiss = turn.cacheMissTokens" in src("AgentHost.kt"),
          "cacheHit/cacheMiss 未落盘")
    check("未知缓存不写成 0%，避免把「上游没说」误读成「一点没命中」",
          "缓存未知" in src("AgentHost.kt"))

    # 网络自愈。手机网络本来就烂，这几条不是「优化」，是「不做就天天白跑」。
    al = src("AgentLoop.kt")
    check("读 finish_reason（length 是唯一「模型没说完但没报错」的信号）",
          'optText("finish_reason")' in client and "val finishReason" in client,
          "finish_reason 没读")
    check("读到一半断线要能认出来（IOException → cut），而不是当成正常结束",
          "var cut = false" in client and "e is java.io.IOException" in client,
          "断流没有识别")
    check("限流/5xx 自动退避重发，并遵守 Retry-After",
          "code == 429" in client and "Retry-After" in client
          and "private fun waitBefore" in client and "BACKOFF_MS" in client,
          "缺退避重试")
    check("重发前先撤掉已吐出的半截（onRestart 一路传到界面）",
          "onRestart" in client and "onRestart" in al and "fun restartTurn" in src("ChatUi.kt")
          and "uiOnRestart" in src("MainActivity.kt") and "streamMark" in src("MainActivity.kt"),
          "作废重来没有打通")
    check("撞输出上限自动续写（finish_reason=length → 替用户说「接着写」）",
          'turn.finishReason == "length"' in al and "LENGTH_NUDGE" in al,
          "length 没有续写")
    check("空回复兜底（白卷 → 替用户推一把再试，推不动才收尾并把话说清）",
          "EMPTY_NUDGE" in al and "MAX_EMPTY_RETRIES" in al and "turn.content.isBlank()" in al,
          "空回复兜底没写")
    check("失败后撤掉没人回答的 user 消息（否则重发一次等于同一句话问两遍）",
          "private fun dropDanglingUser" in al and "dropDanglingUser()" in al,
          "孤儿 user 消息没清理")

    # 思考深度：回答慢的真凶是「模型在想」（每 100 思考字≈1.9 秒），这是唯一有效旋钮。
    # 四个环节缺一不可：档位映射、请求体、被拒回落、拒绝过就别再发。
    cfg_src = src("Config.kt")
    check("思考深度三档映射到 reasoning_effort",
          '"low"' in cfg_src and '"high"' in cfg_src and "object Think" in cfg_src,
          "Think.effort 映射缺失")
    check("请求体按档位带 reasoning_effort（标准档不带）",
          'put("reasoning_effort", effort)' in client and "if (effort != null)" in client,
          "请求体未接思考深度")
    check("思考深度被拒只摘它一个，采样参数不受牵连",
          "isEffortRejected" in client and "effortValue = null" in client
          and "sampling = false" in client,
          "回落逻辑没有独立开关")
    check("拒绝记录按模型分开存，避免每轮白打一次失败请求",
          "effortRejectedFor" in src("AgentSettings.kt") and "effortRejectedFor" in src("AgentHost.kt")
          and "effortUnsupported" in src("AgentHost.kt"),
          "拒绝记录未落地，会每轮重试")
    check("设置页能选思考深度并说明代价", "showThinkPicker" in src("MainActivity.kt")
          and "思考深度" in src("MainActivity.kt"))

    # ---- 多 Provider：接自己的 OpenAI 兼容接口
    # 这一批全是「算错也不报错」的判断：迁错掉默认模型、换通道只改 model 字符串会把 A 的 key
    # 发到 B 的地址、窗口算错每轮吃一次 400、日志里漏一次 key。真机上只表现为「感觉怪怪的」。
    prov = src("Provider.kt")
    host = src("AgentHost.kt")
    ma = src("MainActivity.kt")
    onb = src("OnboardingUi.kt")
    check("通道/选择解析是纯 JVM（迁移、回落、codec 全靠 harness 钉死）",
          "object Providers" in prov and "data class ResolvedModel" in prov
          and "object ProviderCodec" in prov and "object ProviderLines" in prov,
          "Provider 层没写成纯 JVM")
    check("老值（裸 model id）迁移回 WorkBuddy，升级不掉默认模型",
          "if (head in knownIds && tail.isNotEmpty()) return head to tail" in prov
          and "return WORKBUDDY to s" in prov,
          "老值迁移会掉默认")
    setmodel_body = fn_body(host, "fun setModel(")
    check("换通道必须把地址/凭证一起换掉（只改 model 字段 = A 的 key 发到 B 的地址，还常常成功）",
          "private fun buildClient(m: ResolvedModel)" in host
          and "applySelection(m)" in setmodel_body
          and "fun configure(target: ResolvedModel" in client
          and "c.configure(m, tokenSourceFor(m))" in host,
          "setModel 只改了 model 字段，地址与凭证没跟着换")
    check("任务在跑时不许换通道（一半请求发 A、一半发 B，两边的账都对不上）",
          "任务在跑，先别换通道" in host and "sameProvider" in host,
          "换通道没有互斥")
    check("自定义 key 走 Keystore 加密抽屉，清单里不含 key 字段",
          "AndroidKeyStore" in src("Vault.kt") and "AES/GCM/NoPadding" in src("Vault.kt")
          and 'put("key"' not in prov,
          "key 存储/清单不合规")
    check("日志出口统一脱敏（key 最常从上游 400 回显里漏出去）",
          "Vault.scrub(" in host and "object KeyScrub" in prov,
          "日志没脱敏")
    check("选模型弹层有通道页签，长按自定义通道进编辑（换 key / 删除在那页）",
          "fun renderTabs()" in ma and "setOnLongClickListener" in ma
          and "private fun showProviderEditor" in ma,
          "通道页签没接界面")
    check("设置页能添通道（不能只藏在选择器最右那个 ＋ 里）",
          '"API 通道"' in ma and 'settingsRow("＋"' in ma,
          "设置页缺添加入口")
    check("首次打开两条路：登录 / 用自己的 API（后者不需要账号）",
          "onUseOwnApi" in onb and "用自己的 API" in onb and "hasUsableChannel()" in ma,
          "引导页只有登录一条路")

    # ---- 自定义通道「拉取模型」+ 内置清单对齐（1.7.86）
    reg = src("ModelRegistry.kt")
    check("拉模型的地址推导在纯 JVM 里（路径猜错 = 把 key 发去一个不存在的地址）",
          "fun modelsPath()" in prov and "fun modelsUrl()" in prov
          and "object ModelCatalog" in prov,
          "地址推导/解析没放进 Provider.kt")
    check('解析不裸用 optString 读 id（Android 把 null 读成字符串 "null"，清单里就多一条 null）',
          'val id = text(o, "id")' in prov and 'private fun text(o: org.json.JSONObject, key: String)' in prov,
          "id 仍在裸 optString")
    check("拉取是 GET 且读 errorStream（4xx 的正文才说清是 key 错了还是余额没了）",
          'requestMethod = "GET"' in host and "conn.errorStream" in host
          and "fun fetchProviderModels(" in host,
          "拉取请求没按 GET / 没读错误体")
    check("401 与非 JSON 分开报（换 key vs 改地址，给的建议完全不同）",
          "httpCode == 401" in prov and "不是 JSON" in prov,
          "401 没单独处理")
    check("拉取失败不动手填内容；回填走 merge（否则每拉一次窗口标注就被抹回默认）",
          "已经手填的内容不会动" in ma and "ModelCatalog.merge(" in ma
          and "target.setText(" in ma,
          "回填没走 merge")
    check("通道编辑页有「拉取模型」入口 + 单列勾选",
          '"拉取模型"' in ma and "private fun showProviderModelPick(" in ma,
          "拉取入口没接界面")
    check("内置清单对齐 2026-12-14（上架 minimax-m4 / glm-5.4，step-5-preview 转正）",
          '"minimax-m4"' in reg and '"glm-5.4"' in reg and '"step-5", "Step-5"' in reg
          and '"step-5-preview",' not in reg,
          "内置清单没对齐服务端")
    check("老 id step-5-preview 走别名，不落回默认（用户什么都没改，模型不该换）",
          "ALIASES" in reg and "val key = ALIASES[id] ?: id" in reg,
          "别名映射缺失")
    readme = open(os.path.join(ROOT, "README.md"), encoding="utf-8").read()
    check("文案不留过期日期（「限时免费 11/16–11/30」早过去了）",
          "限时免费" not in readme and "11/16" not in readme,
          "README 还有过期日期文案")
    img_block = al[al.find("for ((url, caption) in pendingImages)"):]
    img_block = img_block[:img_block.find("history.put(", 400) + 1] if "history.put(" in img_block else img_block[:1200]
    check("不支持视觉的通道不发 image_url（发了必 400，再被剥图降级吞成空串）",
          "private val seesImages" in al and 'if (!seesImages) return ""' in al
          and "if (seesImages) {" in img_block and "vision = m.vision" in host,
          "视觉能力没接线（挂图那段仍在无条件发图）")
    check("出错文案带通道名（接自定义 API 后「请重新登录 WorkBuddy」是纯误导）",
          'else "$providerLabel 还没配 API key' in client
          and 'else "$providerLabel 拒绝了这个 key' in client,
          "错误文案仍写死 WorkBuddy")
    check("档位进流水账（才能算出低档省了多少秒）",
          '"effort"' in src("TranscriptText.kt") and "turn.reasoningEffort" in src("AgentHost.kt"))
    # 参数被拒这件事必须留痕：它解释「选了低反而更慢」——那一轮其实是标准档 + 一次白跑。
    check("「参数被拒」单独记一条流水账",
          "effortReject" in src("TranscriptText.kt") and "TranscriptText.effortReject" in src("AgentHost.kt"))
    # 文案跟着实测走：低档真能省（约 1/4 思考量），高档没测出增益，就别再暗示「认不认看上游」
    check("设置页给出实测数字，而不是「认不认看上游」的空话",
          "1,221" in src("MainActivity.kt") and "4,592" in src("MainActivity.kt"))
    # AgentHost.inner 是必经的包装层：它逐个转发回调。思考这件事曾经在这里被吞掉——
    # 接口默认空实现，漏转发不报错，只表现为「界面上永远看不到思考」。
    host = src("AgentHost.kt")
    check("包装层转发了思考增量（漏了就会静默吞掉）",
          "override fun onThinking" in host and "t.onThinking(delta)" in host)

    # 手机独占租约：行为在 JVM 侧测，这里钉住「收尾必须交还」这条——
    # 漏掉的话一次异常就让手机被永久占住，别的会话只会一直看到「另一个会话在操作手机」。
    pl = src("PhoneLease.kt")
    pt = src("PhoneTools.kt")
    al_src = src("AgentLoop.kt")
    check("手机独占：租约只认持有者交还（否则别人能撬掉正在跑的会话）",
          "if (owner == id) owner = null" in pl and "if (owner == null || owner == id)" in pl,
          "lease invariant missing")
    check("手机独占：任务收尾一定交还（跑完/出错/被停都要放）",
          "PhoneLease.release(rt.id)" in host,
          "lease release missing in AgentHost")
    check("手机独占：碰屏幕的工具统一先拿租约",
          "if (!ensureLease(owner))" in pt and "PHONE_BUSY" in pt,
          "toolbox doesn't take lease")
    check("手机独占：会话把身份传给循环，撞上别人就收手",
          "toolbox.execute(call.name, args, owner" in al_src and "if (phoneBusy)" in al_src,
          "loop doesn't pass owner or doesn't stop")

    # 子代理：隔离是运行时行为（JVM 侧真跑一遍），这里钉住几条静态契约——
    # 少一条，功能就会以「看起来有、其实没接上」的方式坏掉。
    sa = src("SubAgent.kt")
    check("子代理：只读白名单里没有写操作、没有手机工具",
          'val ALLOWED = setOf("fs_read", "fs_list", "fs_search", "web_fetch", "web_search")' in sa
          and "SUB_READONLY" in sa,
          "subagent whitelist wrong")
    check("子代理：不注入记忆与技能（它只该看得到自己的任务）",
          'memory = { "" }' in sa and 'skills = { "" }' in sa,
          "subagent injects memory")
    check("子代理：目标要能独立看懂，且一个任务最多派 5 次（并行派 3–4 个是常态，卡 3 会误伤）",
          "goal.length < 4" in pt and "MAX_SUB_TASKS = 5" in pt and "SUB_BUDGET" in pt,
          "subagent budget missing")
    check("子代理：海外官网先搜后抓（国内直连超时，真案 2 个子代理烧在 openai/anthropic 上）",
          "海外官网" in sa and "同一个域名 web_fetch 失败 2 次就别再碰" in sa,
          "subagent overseas guidance missing")
    check("子代理：用户点停止时子代理跟着停（不然屏幕停了钱还在花）",
          "externalCancel" in al_src and "parentCancelled = isCancelled" in host,
          "subagent not cancellable")
    check("子代理：不自动续跑（10 轮被续成 30 轮 = 三倍时长，真机实跑 19 分钟）",
          "maxContinues = 0" in sa and "maxContinues: Int = Config.MAX_CONTINUES" in al_src,
          "subagent auto-continue not wired")
    check("子代理：墙钟预算到点收工，单独报 SUB_TIMEOUT（轮数管不住等待时长）",
          "MAX_WALL_MS" in sa and "SUB_TIMEOUT" in sa and "maxWallMs" in sa,
          "subagent wall clock missing")
    check("子代理：熔断报的连击数取拉闸那一刻（不然会出现「连续 0 次失败」）",
          "stuckStreak" in sa and '.put("fail_streak", stuckStreak)' in sa,
          "stuck streak not captured")
    check("task 工具：一个子代理只查一小块（3–5 个对象），大范围要分批派",
          "3–5 个对象" in pt, "task scope guidance missing")
    check("子代理：进度会报给界面，不会一直停在「派子代理…」",
          "onSubProgress" in al_src and "override fun onSubProgress" in src("MainActivity.kt"),
          "subagent progress not forwarded")
    check("子代理：工具只在宿主真接了才出现在工具列表里",
          "if (delegate != null) base.put(TASK_SCHEMA)" in pt,
          "task schema always exposed")
    # 真机实录（GitHub 不可达）：子代理换镜像连抓 39 步 ×15 秒超时，用户干等 14 分钟
    check("子代理：连续失败熔断（FAIL_STREAK_LIMIT 到线拉闸，SUB_STUCK 带换路诊断）",
          "FAIL_STREAK_LIMIT = 4" in sa and "SUB_STUCK" in sa
          and "parentCancelled() || gaveUp" in sa and "System.currentTimeMillis() > deadline" in sa
          and "提前收工" in sa and "不要原样重试同一批地址" in sa,
          "missing sub circuit breaker")
    check("子代理提示词：连续失败 3 次就收手写结论（引擎在第 4 次直接收掉）",
          "立即收手写结论" in sa and "直接收掉你" in sa, "missing sub prompt budget")
    # 子代理熔断刚上线就静默失效过：ok 判定用 startsWith，而 org.json 键序是
    # HashMap 序，err() 出来的串 ok 不在开头 → 4 次失败全被判成功。钉死解析式判定。
    check("工具失败判定用 JSON 解析而非字符串前缀（键序不定，startsWith 漏判失败）",
          'optBoolean("ok", true)' in al and 'optBoolean("ok", true)' in src("MainActivity.kt"),
          "ok detection still prefix-based")

    # 流水账曾经是「只写不读」：数据一直在攒，入口一个都没有，注释里说的
    # 「工作台能拿来看」其实是拿不到（它在 App 私有目录）。这几条钉住入口。
    check("流水账看得见也带得走（只写不读等于没做）",
          "fun showTranscript" in src("MainActivity.kt")
          and "AgentHost.transcriptText" in src("MainActivity.kt")
          and "AgentHost.exportTranscript" in src("MainActivity.kt")
          and "看流水账" in src("MainActivity.kt"),
          "transcript has no entry point")
    check("流水账渲染不依赖 Android（纯 JVM，可跑断言）",
          "import android" not in src("TranscriptText.kt")
          and "fun render(" in src("TranscriptText.kt"),
          "renderer drags in android")

    # 会话恢复（restoreTranscript）曾经只读模型视角的 history——被上下文压缩折成
    # 一行摘要、被落盘截到 240 条，用户往回翻找不到聊过的东西（豆包/DeepSeek 都是全量）。
    # 现在流水账是显示的第一数据源，照片按文件落盘回显。
    ma_src = src("MainActivity.kt")
    check("恢复会话优先走流水账（全量历史，不受压缩截断影响）",
          "Transcript.read" in ma_src and "restoreFromTranscript" in ma_src
          and "restoreFromModelHistory" in ma_src,
          "restore still model-history only")
    check("照片落盘回显：发送时存文件、恢复时解码进气泡",
          "savePhotoFiles" in ma_src and "photos" in ma_src
          and "photos: List<Bitmap> = emptyList()" in src("ChatUi.kt"),
          "photos not persisted")
    check("发消息给流水账记的是界面原文（带文件时 payload 不能画成用户的话）",
          "displayText" in host and "displayText ?: text" in host
          and "photoFiles" in host,
          "transcript user entry still payload")
    check("删会话连照片一起清（不留孤儿文件）",
          'startsWith("$id-")' in host, "orphan photos")
    # 恢复历史堆中间产物卡（2026-11-24 实录：重进一次，find_fonts.py 等
    # 中间脚本卡全堆回来）。两个泄漏点都要堵，与实时路径同一份判定。
    check("恢复历史产物卡走登记判定：fs_write/fs_edit 只补 isDelivered 的成品，"
          "和实时路径（AgentLoop 只给登记过的出卡）一致——中间脚本重进不再堆回一屏",
          "AgentHost.isDeliveredArtifact(p)" in ma_src
          and "isDeliveredArtifact" in src("AgentHost.kt")
          and "runCatching { bench.isDelivered(path) }" in src("AgentHost.kt"),
          "restore artifacts unfiltered")
    check("恢复历史「按名字补卡」只扫最终回答：流水账看下一条是不是 tool，"
          "模型历史看有没有 tool_calls——中途说明里提的脚本名不算数",
          "val midTurn = entries.getOrNull(ei + 1)?.optString(\"type\") == \"tool\"" in ma_src
          and "if (calls == null) answers.append(content)" in ma_src,
          "restore reveal scans mid-turn notes")

    # 崩溃最需要日志，而崩溃正好把内存里那几百行一起带走——所以必须落盘。
    check("日志落盘：崩了/重开也能看到上一次的最后几步",
          "appendLogFile" in host and "restoreLog()" in host and "MAX_LOG_BYTES" in host,
          "log not persisted")
    check("日志能复制（反馈问题不用一屏一屏截图）",
          "复制全文" in src("MainActivity.kt")
          and 'ClipData.newPlainText("运行日志"' in src("MainActivity.kt"),
          "log copy missing")
    check("单条工具结果进上下文有上限（否则每轮重付一次）",
          "MAX_TOOL_CHARS = 32_000" in al_src and "clipToolResult(result.text)" in al_src,
          "tool result not clipped")
    check("异常翻成人话：该等 / 该换网 / 该重登分开说",
          "fun humanize" in src("Errors.kt") and "Errors.humanize" in al_src,
          "errors not humanized")

    # 提示词带偏模型的两种典型方式：把问答当操作任务、凭空编编号。
    check("提示词开头有「先分诊」：不是每条消息都要动手机",
          "先分诊" in body and "不是每条消息都是操作任务" in body, "缺分诊段")
    check("提示词把「用户本轮点名的对象」摆在记忆之上",
          "用户本轮点名的对象" in body and "别默默换成记忆里那个" in body)
    check("提示词要求具体事实先搜再答、查不到别编",
          "web_search" in body and "不要用听起来合理的编号顶上" in body)
    check("提示词禁止偷换角色（企业问成银行的教训）",
          "角色同理，不许偷换" in body and "拿别的角色" in body)
    check("搜索有预算：换关键词最多三次就收手",
          "换关键词最多三次" in body and "空转" in body)
    # 真机实录：模型为「Shizuku 有啥用」在思考里反复权衡搜不搜，5 秒 1504 字后还是直接答
    check("搜还是答判定一次就执行（判据=会不会过期，拿不准默认直接答，禁止反复权衡）",
          "判定一次就执行" in body and "会不会过期" in body
          and "拿不准默认直接答" in body and "别在思考里反复权衡" in body,
          "缺搜/答决策纪律")
    # 真机实录（GitHub 不可达）：主线换镜像连抓 5 次才转向别的来源
    check("抓取失败同样有预算：同一站点连败 2 次按整站不可达处理",
          "整站连同" in body and "别在同一域名试出第四五个 URL" in body,
          "缺站点不可达规则")

    # 实测结论要落在界面上，别让用户按想象的档位效果去调
    cfg = src("Config.kt")
    check("低档文案写明实测收益（约 1/4 思考量）", "1/4" in cfg and "快一半" in cfg, "文案没更新")
    check("高档文案不吹「想得更细」", "想得更细" not in cfg and "几乎没差别" in cfg)
    gw = src("GatewayPlan.kt")
    check("本地网关不再吞掉 reasoning_effort",
          '"reasoning_effort"' in gw, "白名单漏了它，外部客户端设了也没用")

    wb = src("Workbench.kt")
    check("有联网搜索工具，不只是 web_fetch",
          '"web_search"' in wb and "SEARCH_FAILED" in wb and "fun parseHits" in wb,
          "缺少 web_search 实现")
    check("web_search 声明了 schema（否则模型看不见）", '"name": "web_search"' in wb)
    # 真机实录（GTA6 悬赏调研）：旧口径「用关键词」鼓励模型堆引号短语，
    # 必应零匹配就回热门填充页——三次不同查询回一模一样的四条
    check("web_search 查询词口径：短自然句、别堆关键词加引号（旧口径「用关键词」已废）",
          "像用户手动搜索那样写短自然句" in wb and "别堆一串关键词" in wb,
          "missing query discipline wording")
    check("热门填充检测：不同 query 返回同一批 URL 要明确告诉模型换说法",
          "lastSearchSig" in wb and "疑似热门填充" in wb and "热门填充页" in wb,
          "missing fill detection")
    # 云端搜索 API（1.7.73）：两家按内容分流，抓取只垫底。草稿里的参数有两处是错的
    # （Keenable 不收 count、Tavily 忽略 language），实测后按真接口写
    bp_src = io.open(os.path.join(ROOT, "tools", "build_apk.py"), encoding="utf-8").read()
    # 2026-12-14：搜索 key 从「编进包」改成「用户自己填」。公开仓库停更的根子
    # 就是它——APK 里的字符串能原样抠出来，一推送 key 就跟着进历史。
    sk = src("SearchKeys.kt")
    sf = src("SearchFallback.kt")
    check("搜索 key 不再编进包（Secrets/Config 里都没有它们）",
          "TAVILY_API_KEY" not in bp_src and "KEENABLE_API_KEY" not in bp_src
          and "TAVILY_API_KEY" not in cfg and "KEENABLE_API_KEY" not in cfg,
          "构建注入还在，key 迟早又进包")
    check("搜索 key 存 Vault（和自定义通道同一套加密抽屉）",
          "Vault.put(" in sk and "Vault.get(" in sk and "object SearchKeys" in sk,
          "key 没进加密存储")
    check("搜索 key 走 lambda 取值（填完立刻生效，不重建 Workbench）",
          "tavilyKey = { SearchKeys.get(" in host and "private val tavilyKey: () -> String" in wb,
          "Workbench 又把 key 定死在构造时了")
    check("没填 key 先试免 key 公共端点，且不带凭证头",
          "fun keylessSearch(" in wb and "keylessFetcher(KEENABLE_URL, body, MAX_API_BYTES)" in wb
          and "emptyMap(), max, SearchFallback.KEYLESS_TIMEOUT_MS" in wb,
          "免 key 那条路没接上")
    check("免 key 超时上限 3 秒（慢了就是让用户白等一次注定失败的请求）",
          "KEYLESS_TIMEOUT_MS = 3_000" in sf and "if (timeoutMs > 0) timeoutMs else 10_000" in wb,
          "免 key 没用短超时")
    check("连续失败 3 次冷却 10 分钟，且冷却期不顺延（否则永远不解封）",
          "FAIL_LIMIT = 3" in sf and "COOLDOWN_MS = 10 * 60_000L" in sf
          and "if (now < blockedUntil) return" in sf,
          "冷却口径缺失")
    check("冷却中直接走抓取链，并把原因写进 fallbacks",
          "冷却中" in wb and "keylessGuard.allowed(clock())" in wb, "冷却没接进降级链")
    check("设置里有「搜索 API」入口 + 保存/清除两条路",
          "showSearchApi()" in ma and "confirmClearSearchKeys" in ma
          and '"搜索 API"' in ma, "设置入口没接")
    check("搜索三层兜底：API → 另一家 API → 抓取链路",
          "fun apiSearch(" in wb and "tavilySearch(" in wb and "keenableSearch(" in wb
          and "apiSearch(q, n, src, tried)?.let { return it }" in wb,
          "missing api layer")
    check("apiSearch 按 content 分流：intl 先 Keenable，其余先 Tavily",
          'if (source == "intl" || source == "en")' in wb
          and "listOf(ApiEngine.KEENABLE, ApiEngine.TAVILY)" in wb,
          "missing content routing")
    check("Tavily 请求：Bearer 鉴权 + max_results + basic 深度（advanced 是 2 credits）",
          '"Authorization" to "Bearer $key"' in wb and '"search_depth", "basic"' in wb,
          "tavily request wrong")
    check("Keenable 请求用 max_results（传 count 会 400）+ snippet_max_length 服务端先截",
          '"max_results", n' in wb and '"snippet_max_length", API_SNIPPET_MAX' in wb
          and '"X-API-Key" to key' in wb,
          "keenable request wrong")
    check("API 摘要客户端也兜底截断（摘要当原文引用会把上下文撑爆）",
          "take(API_SNIPPET_MAX)" in wb and "const val API_SNIPPET_MAX = 400" in wb,
          "snippet not capped")
    check("没配 key 只记 fallback、不报错不卡对话（Keenable 另有免 key 一路）",
          'tried.add(e.label + "：没配 key")' in wb, "missing key skip")
    check("Tavily 用量记账 + 到线提醒（1000 次/月，用完了会自动降级）",
          "fun bumpUsage(" in wb and "TAVILY_SOFT_LIMIT" in wb and "1000 次/月" in wb,
          "missing quota tracking")
    check("Keenable 余额来自响应里的 credits_remaining（不自己瞎数）",
          "credits_remaining" in wb and "KEENABLE_LOW_CREDITS" in wb, "missing keen usage")
    check("source 参数说明带 cn / intl（模型得有个口子表达「按内容分流」）",
          "cn（中文内容" in wb and "intl（英文资料" in wb, "schema lacks cn/intl")
    check("提示词写明按内容选 source + 不对路最多再试一次",
          "搜索按内容选 source" in prompt and "中文 cn" in prompt and "intl" in prompt
          and "最多换一种说法再搜一次" in prompt,
          "prompt lacks engine routing")
    check("html_preview 全链路接线（schema + 分发 + 渲染回调 + 浏览器打开）",
          '"name": "html_preview"' in wb and '"html_preview" -> htmlPreview' in wb
          and "fun onOpenHtml" in src("AgentLoop.kt")
          and "override fun onOpenHtml" in src("MainActivity.kt")
          and "HtmlPreview.build" in src("MainActivity.kt")
          and "ArtifactServer.start" in src("MainActivity.kt"),
          "渲染链路有断点：写完网页用户看不到")
    # 真机实录：模型计划「写 HTML 复习页 + html_preview」，中途写成 .md，还拿 .md 去渲染，
    # 然后把计划漂移合理化成「不需要 html_preview」。报错要给条路，提示词要管计划纪律。
    check("html_preview 报错给条路（md 不用渲染 / 想要网页先写 .html）",
          "md 文件不用渲染" in wb and "再调 html_preview" in wb, "报错没指路")
    check("提示词有计划纪律（改路要明说，承诺过的产物别凭空消失）",
          "列过的计划要执行完" in src("PhonePrompt.kt"), "missing plan discipline")
    check("text_shot 全链路接线（schema + 引擎注入 + 白名单 + 产物卡 + 插图链路）",
          '"name": "text_shot"' in wb and '"text_shot" -> textShot' in wb
          and "shotEngine = TextShot" in src("AgentHost.kt")
          and "benchNames" in src("PhoneTools.kt")
          and '"text_shot"' in src("AgentLoop.kt")
          and '"name": "text_shot"' in wb and '"image", "img", "picture"' in src("DocxWriter.kt")
          and "ShotText.wrap" in src("TextShot.kt"),
          "运行截图链路有断点：跑完命令出不了图")
    check("xlsx_write 全链路接线（schema + 分发 + 附件读取 + 预览 + 白名单）",
          '"name": "xlsx_write"' in wb and '"xlsx_write" -> xlsxWrite' in wb
          and "XlsxWriter.write" in wb
          and '"xlsx"' in src("FileText.kt") and "xlsxToMarkdown" in src("OfficeText.kt")
          and "benchNames" in src("PhoneTools.kt") and '"xlsx_write"' in src("AgentLoop.kt")
          and '"xlsx" -> OfficeText.xlsxToMarkdown' in src("MainActivity.kt"),
          "表格链路有断点：写出的 xlsx 用户读不到")
    check("chart_write 全链路接线（schema + 分发 + 引擎注入 + 白名单 + 布局层存在）",
          '"name": "chart_write"' in wb and '"chart_write" -> chartWrite' in wb
          and "chartEngine = ChartShot" in src("AgentHost.kt")
          and "benchNames" in src("PhoneTools.kt") and '"chart_write"' in src("AgentLoop.kt")
          and "ChartText.plan" in wb and "fun niceTicks" in src("ChartText.kt"),
          "图表链路有断点：数据画不出图")
    py = src("PyRuntime.kt")
    check("python_run 的 NOT_READY 分四种情形给准确口径（started/downloading/stalled）",
          '"started"' in py and '"downloading"' in py and '"stalled"' in py
          and "已下载" in py and "现在重试没有用" in py,
          "下载状态口径又含糊了，模型会反复调用陷入长思考")
    check("下载看门狗在位（进度时间戳 + 卡死掐断连接），否则死连接占锁挡住所有重试",
          "STALL_MS" in py and "lastProgressAt" in py and "currentConn?.disconnect()" in py
          and "progressBytes" in py,
          "下载卡死时用户换网络也没法重试")
    check("rootfs 直连源在前、镜像兜底（仓库已公开，直连实测可用；ghfast 常整站失联）",
          py.index('"https://github.com/pink-sys') < py.index("ghfast.top"),
          "下载源顺序不对：ghfast 不稳，不该排第一")
    check("注释写明仓库必须公开（私有仓库 release 匿名一律 404，真机踩过）",
          "私有仓库的 release 匿名一律 404" in py,
          "私有仓库 404 的教训没写进注释，下次还会踩")
    check("搜索页用桌面 UA（移动版 HTML 解析不稳）",
          "UA_DESKTOP" in wb and "searchFetcher" in wb)
    check("搜索源顺序：百度移动版 → 搜狗 → 360 → 必应（必应对国内长尾基本给噪声，实测）",
          "BAIDU_M(" in wb and "SOGOU_M(" in wb and "SO360(" in wb
          and wb.index("BAIDU_M(") < wb.index("SOGOU_M(") < wb.index("SO360(") < wb.index("BING_CN("),
          "搜索源顺序不对")
    check("DuckDuckGo 已移除（国内三入口全部不可达，留着只白等连接超时）",
          "DDG(" not in wb.split("enum class SearchEngine")[1].split("WEIXIN(")[0],
          "DDG still in engine chain")
    check("搜索降级链路写进运行日志（流水账只剩前 300 字，fallbacks 会被截掉）",
          "logger(" in wb and "先试过" in wb and "logger = { log(it) }" in host,
          "search fallback not logged")
    check("微信搜索单独成源，只由 source=weixin 选用（公众号文章粒度粗，不该混进默认链）",
          "weixin = true" in wb and 'src == "weixin"' in wb,
          "weixin source missing")
    check("反爬页要认出来（855KB 的「安全验证」壳别当成「0 条」）",
          "fun captchaMarker" in wb and "x5secdata" in wb and "ds_svcp" in wb,
          "captcha detection missing")
    check("URL 里的裸空格要编码（微信跳转链接实测带空格，抓取层会抛异常）",
          "fun safeUrl" in wb and 'replace(" ", "%20")' in wb,
          "url sanitizer missing")
    check("微信结果明确告知抓不到正文（别让模型在 web_fetch 上白烧）",
          "抓不到正文" in wb, "weixin fetch caveat missing")
    check("搜索页按大页额度读（百度结果在 687KB 处，512KB 会全截掉）",
          "MAX_SEARCH_BYTES" in wb and "MAX_SEARCH_BYTES = 3 * 1024 * 1024" in wb
          and "searchFetcher(engine.url(q), MAX_SEARCH_BYTES)" in wb,
          "搜索又退回 MAX_FETCH_BYTES 了")
    check("httpGet 自己跟重定向（含跨协议）",
          "instanceFollowRedirects = false" in wb and "getHeaderField(\"Location\")" in wb
          and "MAX_REDIRECTS" in wb)
    check("引擎退让原因要带出来（否则只看到噪声不知道谁失败了）",
          '"fallbacks"' in wb)
    check("百度注释写明跳转链接交给 web_fetch 跟 302", "/link?url=" in wb)

    # ---- 前台浏览器（1.7.76 P0）：Workbench 只是转发口，判定在 BrowserKit / BrowserPage。
    # 这几条守的是「混进来就编不进 JVM 测试」和几条安全红线——它们失效时都不会报错，
    # 只会在真机上表现成「点了没反应」「越权能读本机文件」。
    bk = src("BrowserKit.kt")
    bpage = src("BrowserPage.kt")
    bt = ["browser_open", "browser_state", "browser_act", "browser_shot", "browser_takeover"]
    check("浏览器全链路接线（schema + 分发 + 注入 + 入口 + 页面）",
          all(('"name": "%s"' % n) in wb for n in bt)
          and all(('"%s" -> browserOrOff()' % n) in wb for n in bt)
          and "private val browser: BrowserBridge? = null" in wb
          and "browser = BrowserPage" in src("AgentHost.kt")
          and "onBrowser = { showBrowser() }" in src("MainActivity.kt")
          and "object BrowserPage : Workbench.BrowserBridge" in bpage,
          "browser not wired end to end")
    # 这条是红线中的红线：addJavascriptInterface 等于给页面里的任意 JS 开一个回调 App 的洞，
    # 打开一个恶意网页就能读手机上的东西。只允许 evaluateJavascript 单向驱动。
    # 认「调用」而不是「这个词」：注释里本来就要写它为什么不能用
    check("浏览器安全红线：不用 addJavascriptInterface（页面 JS 调不到 App）",
          "addJavascriptInterface(" not in bpage,
          "用了 addJavascriptInterface，页面 JS 能回调 App")
    check("浏览器互斥：control=user 拒执行，手指一碰就切 user",
          "if (control == CONTROL_USER)" in bpage and "USER_CONTROL" in bpage
          and "MotionEvent.ACTION_DOWN" in bpage and "setControl(CONTROL_USER" in bpage,
          "missing mutual exclusion")
    check("浏览器只在前台工作（不在前台一律拒绝，退后台停渲染）",
          'if (host == null) return BrowserKit.errJson("BROWSER_BG"' in bpage
          and "fun pause(reason: String): Boolean" in bpage and "BrowserPage.pause(" in src("MainActivity.kt"),
          "browser runs in background")
    # worker 线程等 WebView 必须有超时：一张卡死的页面会把整条 agent 线程挂死，比报错糟得多
    check("主线程桥带超时（卡死页面不挂掉整条 agent 线程）",
          "CountDownLatch" in bpage and "latch.await(timeoutMs" in bpage
          and "main.post { loadWaiter = null }" in bpage,
          "missing timeout on main-thread bridge")
    check("DOM 编号同源：state 与 act 拼同一段 pickJs（selector 版也必须同源）",
          "fun pickJs(root: String? = null, inView: Boolean = true)" in bk
          and bk.count("var ELS = ${pickJs(root, inView)}") >= 3,
          "state/act 未共用 pickJs，编号会错位")
    # 定向细读：browser_state 带 selector 只读一块子树；匹配不到要报 NO_SUCH_ELEMENT，
    # 不能返回空摘要——空摘要看着像「这块没内容」，模型会跑去截图猜。
    check("browser_state 支持 selector 定向细读（匹配不到报 NO_SUCH_ELEMENT）",
          'args.optString("selector", "")' in bpage and "NO_SUCH_ELEMENT" in bpage
          and "BAD_SELECTOR" in bpage and 'out.put("scope", sel)' in bpage
          and '"selector"' in wb,
          "selector 没接进 state，或没区分「没匹配到」和「这一块是空的」")
    check("selector 改了范围，act 的编号跟着改（否则点 3 落到整页第 3 个）",
          "private var stateRoot" in bpage and "stateRoot = sel" in bpage
          and "BrowserKit.clickJs(action.index, scope, inView)" in bpage
          and "BrowserKit.typeJs(action.index, action.text, scope, inView)" in bpage
          and "stateRoot = \"\"" in bpage,
          "act 没跟着 state 的范围数编号")
    check("感知扩容：摘要 40k / 元素 300 / 单元素 120 字",
          "const val DOM_MAX_CHARS = 40_000" in bk and "const val MAX_ELEMENTS = 300" in bk
          and "const val ELEMENT_TEXT_MAX = 120" in bk
          and "slice(0, $ELEMENT_TEXT_MAX)" in bk,
          "三个上限没一起调，或只改了一个")
    # 服务端 extract 的上限：改小看不出错，只会「正文读到一半就没了」，模型以为文章结束。
    srv = open(os.path.join(ROOT, "server", "stream_browser.py"), encoding="utf-8").read()
    check("服务端 extract 上限 12_000，且只在切片处用一次（别又冒出第二个 4000）",
          "EXTRACT_CAP = 12000" in srv and srv.count("EXTRACT_CAP") == 2
          and "text[:EXTRACT_CAP]" in srv and "4000" not in srv,
          "服务端 EXTRACT_CAP 不是 12000，或残留旧的 4000 口径")
    check("定向细读不按视口筛（那段常在屏幕外，筛了就什么都读不到）",
          "if ($inView && (r.bottom < 0 || r.top > vh)) continue;" in bk,
          "selector 模式还在按视口筛")
    # 流式字段的显式 null：Android 的 org.json 把 `"content": null` 读成字符串 "null"，
    # 拼进正文就是 nullnullnull（1.7.84 真机：一轮刷出 317 个 null 气泡、318 条思考行）。
    # 取 delta 一律走 optText，全文不许再出现裸的 optString。
    cc = src("CloudClient.kt")
    check("流式字段防 JSON null（content / reasoning / finish_reason 一律走 optText）",
          "fun JSONObject.optText(" in cc and 'if (isNull(key)) ""' in cc
          and 'delta.optText("content")' in cc
          and 'delta.optText("reasoning_content")' in cc
          and 'choice.optText("finish_reason")' in cc
          and "optString(" not in cc,
          "还有地方直接用 optString，显式 null 会被读成字符串 \"null\"")
    check("摘要截断按行（切一半的元素行编号看着对，点下去是错的）",
          "for (line in raw.lineSequence())" in bk, "clipDom 又回到 take(N) 了")
    check("URL 白名单只收 http/https（file: 能读本机文件，javascript: 能执行脚本）",
          "fun normalizeUrl(" in bk and '"://"' in bk and "https://" in bk,
          "url whitelist missing")
    check("浏览器截图存 images/img-*.jpg（images_clean 按 img- 前缀认引用）",
          'img-$stamp-web.jpg' in bpage, "shot 文件名缺 img- 前缀，会被当无引用图删掉")
    check("下载接住落工作台不自动打开 + 登录态走系统 CookieManager",
          "setDownloadListener" in bpage and "downloads" in bpage
          and "CookieManager" in bpage, "missing download/cookie handling")
    check("交还带交接记录，模型下一步先重读页面（不按旧状态硬点）",
          "handover" in bpage and "pendingHandover" in bpage and "先 browser_state 重读" in bpage,
          "missing handover journal")
    check("BrowserKit 在 JVM 清单、BrowserPage 不在（后者引 Android API）",
          "BrowserKit.kt" in CORE_FILES and "BrowserPage.kt" not in CORE_FILES,
          "browser files misplaced in CORE_FILES")
    check("提示词写明：网页要交互才开浏览器、一次一步、接管时不抢",
          "网页要交互才开浏览器" in prompt and "browser_open" in prompt
          and "control=user 就停手等交还" in prompt,
          "prompt lacks browser rules")
    check("提示词写明「先粗后细」：整页定位后用 selector 细读，别反复拉整页",
          "先粗后细" in prompt and "再带 selector 只读那段" in prompt,
          "prompt lacks coarse-then-fine reading rule")

    # ---- 前台浏览器 P0 补丁（1.7.78）：切页不停 + 聊天里一张状态卡 + 暂停提示收敛。
    # 这几条失效时都不会报错：只会表现成「回聊天说句话，浏览器自己停了」，
    # 或者「切了五次 tab，聊天里刷出五条一模一样的暂停提示」。
    ma = src("MainActivity.kt")
    bc = src("BrowserCard.kt")
    cu = src("ChatUi.kt")
    i_resume, i_pause = ma.index("override fun onResume()"), ma.index("override fun onPause()")
    i_stop, i_destroy = ma.index("override fun onStop()"), ma.index("override fun onDestroy()")
    resume_body, pause_body = ma[i_resume:i_pause], ma[i_pause:i_stop]
    stop_body = ma[i_stop:i_destroy]
    check("浏览器：切页不停，暂停只挂在 onStop（onPause 里已不再停）",
          "BrowserPage.pause(" in stop_body and "BrowserPage.pause(" not in pause_body,
          "onPause 里还在停浏览器")
    check("浏览器：从后台回来不自动续跑（卡片上点「继续」才动）",
          "BrowserPage.resume()" not in resume_body and "BrowserPage.attach(this)" in resume_body,
          "onResume 自动 resume，用户没机会选")
    check("暂停提示不进聊天流（旧文案删干净，状态只写进卡片）",
          "浏览器已暂停（刚才切到后台了）" not in ma, "暂停提示还在往聊天里插消息")
    check("状态卡：长在消息流里、原地更新、一次只一张（新任务把旧卡顶成灰态）",
          "fun browserCard(" in cu and "feed.addView(n.box" in cu
          and "cur.taskId != s.taskId" in cu and "markBrowserCardEnded" in cu
          and "TYPE_APPLICATION_OVERLAY" not in cu,
          "browser card not in feed / not deduped")
    check("状态卡数据只来自引擎（聊天 UI 不碰 WebView）",
          "BrowserPage.snapshot()" in ma and "WebView" not in cu
          and "val task = BrowserCard.Task()" in bpage,
          "card reads WebView directly")
    check("状态卡动作接线（回到浏览器 / 暂停-继续 / 结束）",
          "onBrowserAction = { act -> onBrowserCardAction(act) }" in ma
          and all(('"%s"' % a) in ma for a in ("open", "pause_toggle", "end")),
          "card actions not wired")
    check("暂停时动作被拒且话说得清（BROWSER_PAUSED，不让模型猜）",
          "BROWSER_PAUSED" in bpage
          and "if (task.paused) return pausedError()" in bpage
          and '"paused", true' in bpage,
          "paused not guarded in act/open")
    check("状态卡缩略图复用 browser_shot 的落盘图，不另存一份",
          "img-$stamp-web.jpg" in bpage and "thumbRefresh" in bpage and "inSampleSize" in cu,
          "thumbnail path/view mismatch")
    check("切页时 WebView 挪进停放位（不摘下来：摘了宽高是 0，缩略图就截不出来）",
          "fun dock(into: ViewGroup)" in bpage and "BrowserPage.dock(browserDock)" in ma
          and "translationX = -20_000f" in ma and "visibility = View.INVISIBLE" not in ma,
          "停放位摘下来或设成 INVISIBLE：前者宽高为 0，后者 WebView 直接停帧")
    check("BrowserCard 在 JVM 清单（状态机要能在 harness 里跑）",
          "BrowserCard.kt" in CORE_FILES, "BrowserCard missing from CORE_FILES")

    # ---- 聊天界面小修（1.7.79）：提示小字收进状态卡 + 滚动只在底部跟随 + 首图。
    # 这三条失效都不会报错：只会表现成「气泡之间夹一堆灰字」「翻上去又被拽回底部」
    # 「卡片一出来是个空洞」。
    cs = src("ChatScroll.kt")
    check("接管/交还不再往聊天流插小字（状态只写在卡片的状态词上）",
          "浏览器交给你了" not in ma and "已交还浏览器" not in ma
          and "onControlChanged" not in ma and "onControlChanged" not in bpage,
          "control change still inserts a note line")
    check("压缩摘要等非浏览器注记照旧（addNote 还在，摘要行还走它）",
          "fun addNote(" in cu and "早期消息已压缩" in ma, "addNote removed or summary note lost")
    check("滚动跟随判定抽成纯 JVM，一处判断管住所有 scrollDown 调用点",
          "fun scrollDown()" in cu and "val stick = atBottom()" in cu
          and "ChatScroll.atBottom(" in cu and "ChatScroll.kt" in CORE_FILES,
          "scroll follow not centralized / not testable")
    check("翻上去时不滚，只露「回到底部」（用户自己滑回来就恢复跟随）",
          "回到底部" in cu and "fun jumpToBottom()" in cu
          and "setOnScrollChangeListener" in cu and "fun syncJump()" in cu,
          "jump-to-bottom missing")
    check("阈值钉成常量（200dp），不写死魔法数字",
          "const val SLACK_DP = 200" in cs and "ChatScroll.SLACK_DP" in cu,
          "scroll slack hardcoded")
    check("首图：页面加载完成就补截一张（只在还没首图时，不跟操作后刷新重复）",
          "if (!task.ended && task.thumb.isEmpty()) thumbRefresh()" in bpage,
          "no first thumbnail on page finished")
    check("缩略图没来之前是占位不是空洞（浅灰底 + 加载中，图到了一起收起）",
          "加载中" in cu and "thumbHint" in cu and "v.thumbHint.visibility = View.GONE" in cu,
          "thumbnail placeholder missing")

    # ---- 结束要干净、新开要顺（1.7.80）
    # 这几条失效都不报错：只表现成「说明明新开，结果回到旧页面」「暂停时怎么都开不了新的」。
    wbk = src("Workbench.kt")
    open_body = bpage[bpage.index("override fun open("):bpage.index("override fun state(")]
    check("browser_open 不受暂停限制（开页时顺手 resume，不报 BROWSER_PAUSED）",
          "pausedError()" not in open_body and "BROWSER_PAUSED" not in open_body
          and "if (task.paused) resume()" in open_body,
          "open still blocked by pause")
    check("结束 = 彻底释放（销毁页面、清地址/交接记录/控制权，只留卡片那笔账）",
          "fun endTask()" in bpage and "releaseView()" in bpage
          and "runCatching { w.destroy() }" in bpage and "pendingHandover = null" in bpage,
          "endTask does not release the page")
    check("新开与「在当前页导航」分开（只有 fresh 才新开一个任务）",
          "BrowserCard.openMode(" in bpage and "enum class OpenMode { NEW, NAVIGATE }" in bc
          and 'args.optBoolean("fresh", false)' in wbk and '"fresh"' in wbk,
          "open mode not separated")
    check("结束后卡片只是记录（三个按钮全失效，含「回到浏览器」）",
          "v.openBtn.visibility = if (s.ended) View.GONE else View.VISIBLE" in cu
          and "v.openBtn.visibility = View.GONE" in cu,
          "ended card still clickable")
    check("没有页面时不放一张空白浏览器页（说一句让它开）",
          "if (!BrowserPage.isOpen())" in ma and "浏览器还没打开页面" in ma,
          "blank browser page still opens")
    check("提示词写明：跑着时「打开」=当前页导航、只有「新开一个」才 fresh、结束过直接开",
          "「打开 xxx」= 当前页导航过去" in prompt and "才带 fresh=true" in prompt
          and "不会被暂停挡住" in prompt,
          "prompt lacks open/navigate rules")

    # ---- 默认不进浏览器 + 缩略图不慢一帧（1.7.81）
    # 这两条失效都不报错：只表现成「说打开网页，聊天直接被浏览器顶掉」，
    # 和「卡上永远是上一步的画面，下一步才补上」。
    check("开页不抢界面（默认停停放位，点卡片「回到浏览器」才上屏）",
          "fun ensureMounted()" in bpage and "ensureMounted()" in open_body
          and "ensureVisible()" not in open_body
          and "BrowserPage.dockHost = browserDock" in ma,
          "browser_open still pushes the page to the front")
    check("缩略图两拍：动作后等一拍再截 + 慢站点补一拍（否则卡片永远慢一步）",
          "THUMB_SOON_MS" in bpage and "THUMB_LATE_MS" in bpage
          and "main.postDelayed({ shootThumb(ticket) }, THUMB_SOON_MS)" in bpage
          and "main.postDelayed({ shootThumb(ticket) }, THUMB_LATE_MS)" in bpage
          and "thumbTicket.incrementAndGet()" in bpage
          and "if (ticket != thumbTicket.get()) return" in bpage,
          "thumbnail shot before the frame lands (card lags one step)")

    # ---- 第二块：服务器浏览器直播（卡片自动出、点卡片看直播）
    # 这几条失效都不报错，只表现成「任务跑着但聊天里什么都没有」「地址漏进聊天记录」。
    rk = src("RelayCard.kt")
    rw = src("RelayWatch.kt")
    check("服务器浏览器状态映射抽成纯 JVM（harness 能把 done/error/user 三类词钉死）",
          "object RelayCard" in rk and "RelayCard.kt" in CORE_FILES
          and "fun phase(status: String): Phase" in rk and "fun taskIdFrom(" in rk,
          "relay status logic not testable")
    check("轮询直连：按 task_id 读 browse-<id>.json，带 X-Relay-Token（不靠模型 relay get 刷屏）",
          '"/files/" + name' in rw and 'setRequestProperty("X-Relay-Token", token)' in rw
          and "RelayCard.statusFile(id)" in rw and "INTERVAL_MS" in rw,
          "relay poller missing")
    check("relay 工具一跑完就开盯（browse 才出卡，其它动作安静返回）",
          'if (name == "relay") RelayWatch.offer(result)' in ma
          and "fun offer(toolResult: String)" in rw,
          "relay run not hooked")
    check("服务器卡和手机卡各占一格（互不顶成灰卡）",
          "private var relayBcard" in cu and "val isRelay = s.kind == RelayCard.KIND" in cu
          and "if (isRelay) relayBcard = null else bcard = null" in cu,
          "relay card shares the local slot")
    check("点卡片就是看直播（整卡 + 「看直播」药丸都走 relay_open）",
          '"relay_open"' in cu and 'card.setOnClickListener { onBrowserAction("relay_open") }' in cu
          and 'private fun openLiveView()' in ma,
          "relay card is not the live entry")
    # 只看代码行：注释里写着「不碰 /stream/stop」是我们要的说明，不该把它自己判成违规
    code_only = lambda s: "\n".join(
        l for l in s.splitlines() if not l.strip().startswith(("*", "//", "/*")))
    check("看直播走 openViewer（不当成 agent 的浏览器任务），关页不停服务器任务",
          "fun openViewer(url: String): Boolean" in bpage and "viewer = true" in bpage
          and "/stream/stop" not in code_only(bpage) and "/stream/stop" not in code_only(rw)
          and "/stream/stop" not in code_only(ma),
          "viewer mode missing / stops server task on close")
    check("直播地址含 token：不进聊天、不进模型上下文（不记 URL、state/shot 一律拒绝）",
          "RelayWatch.viewerUrl()" in ma and "addNote(url" not in ma
          and 'if (viewer) return BrowserKit.errJson(' in bpage
          and "if (viewer) {" in bpage,
          "viewer URL can leak into chat/context")
    check("提示词写明：卡自己出现别刷屏、直播地址不复述、点按即接管",
          "会自己出现一张状态卡" in prompt and "不要复述给用户" in prompt
          and "点一下就是用户接管" in prompt,
          "prompt lacks server-browser rules")

    loop = src("AgentLoop.kt")
    check("背景资料注入头写明「与本轮冲突以本轮为准」", "一律以本轮消息为准" in loop)
    check("注入的背景资料会报到宿主并进流水账",
          "onExtras" in loop and "override fun onExtras" in src("AgentHost.kt")
          and "TranscriptText.extras" in src("AgentHost.kt"))
    check("AgentLoop 挂了动作核对提示", "withVerifyHint(call.name" in loop)
    check("核对提示只挂给会改界面的动作",
          'val MUTATING = setOf(' in loop and '"phone_screenshot"' not in loop.split("val MUTATING")[1][:400])
    check("核对提示确实进了历史（不是只给界面看）",
          "withVerifyHint(call.name, clipToolResult(result.text))" in loop)

    tools_src = src("PhoneTools.kt")
    check("PhoneTools 里已无重复的提示词定义", "object PhonePrompt" not in tools_src)


def check_speed_analyzer():
    """耗时分析脚本自测。

    这个脚本是用来判断「低档到底有没有用」的裁判。裁判自己算错，比没有裁判更糟：
    它会让人凭一组错数字删掉一个本来有效的功能。所以这里喂一份人造流水账，
    把「分组、配对、判词」三段都压一遍。
    """
    work = tempfile.mkdtemp(prefix="wb-speed-")
    try:
        rows = []
        for i in range(9):
            rows.append({"type": "turn", "first": 1300, "total": 5200, "reasoning": 900,
                         "out": 220, "in": 9000, "model": "hy3", "cacheHit": 8000,
                         "cacheMiss": 1000, "effort": ""})
            rows.append({"type": "turn", "first": 1310, "total": 5400, "reasoning": 880,
                         "out": 230, "in": 9000, "model": "hy3", "cacheHit": 7900,
                         "cacheMiss": 1100, "effort": "low"})
        rows.append({"type": "effort_reject", "body": "unsupported parameter: reasoning_effort"})
        with open(os.path.join(work, "s1.jsonl"), "w", encoding="utf-8") as f:
            for r in rows:
                f.write(json.dumps(r, ensure_ascii=False) + "\n")

        proc = subprocess.run(
            [sys.executable, os.path.join(ROOT, "tools", "analyze_speed.py"), "--dir", work],
            capture_output=True, text=True, encoding="utf-8", errors="replace",
        )
        out = proc.stdout or ""
        check("耗时分析脚本能跑通", proc.returncode == 0, (proc.stderr or "")[-200:])
        check("分析脚本按档位分组并能配对比较",
              "低档 vs 标准" in out and "首字：标准" in out, out[-300:])
        check("分析脚本会指出「参数没被认」这种情况",
              "没认这个参数" in out, out[-300:])
        check("分析脚本会翻译「参数被拒」这条流水账",
              "拒绝过这个参数" in out, out[-300:])
    finally:
        shutil.rmtree(work, ignore_errors=True)


def main():
    for name in CORE_FILES:
        if not os.path.exists(os.path.join(SRC, name)):
            sys.exit("缺少源文件：%s" % name)

    work = tempfile.mkdtemp(prefix="wbagent-")
    print("== 静态检查 ==")
    static_checks()
    check_speed_analyzer()
    print("工作目录：%s" % work)
    cp = build(work)
    print("JVM 编译完成")

    port = free_port()
    server = ThreadingHTTPServer(("127.0.0.1", port), Handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    print("假模型服务器已启动：127.0.0.1:%d\n" % port)

    # shell 工具需要一个能用的解释器。桌面上没有 /system/bin/sh，探测本机的 sh；
    # 探测不到就只测「该拒的有没有拒」，不假装测过真实执行。
    sh_path = shutil.which("sh")
    print("shell 解释器：%s" % (sh_path or "未找到（只测拒绝逻辑）"))

    cmd = [java_path("java"), "-Dfile.encoding=UTF-8", "-cp", cp, "AgentHarnessKt", "http://127.0.0.1:%d" % port]
    if sh_path:
        cmd.append(sh_path)
    # 超时给 300 秒：harness 已经涨到 1 分半以上，180 秒在慢一点的本机上会
    # 把「跑完了但还在收尾」误判成卡死——那样看到的是 TimeoutExpired，不是哪个断言红了。
    proc = subprocess.run(
        cmd, capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=300,
    )
    server.shutdown()

    print("== Kotlin 侧断言 ==")
    results = {}
    for line in proc.stdout.splitlines():
        if line.startswith("RESULT|"):
            _, name, status, detail = (line.split("|", 3) + ["", "", ""])[:4]
            ok = status == "OK"
            results[name] = (ok, detail)
            # 之前这里只打印不记账，Kotlin 侧断言失败也不会让脚本失败——
            # 「全绿」有一半是假的。现在两边共用同一个 passed/failed。
            if ok:
                passed.append("kt:" + name)
                print("  [ok] " + name)
            else:
                failed.append("kt:%s — %s" % (name, detail))
                print("  [!!] %s — %s" % (name, detail))
        elif line.strip() and line != "DONE":
            print("    " + line)
    if proc.returncode != 0:
        print(proc.stderr[-2000:], file=sys.stderr)
        failed.append("kotlin: 进程退出码 %d" % proc.returncode)

    print("\n== 清单与可见性 ==")
    mf = io.open(os.path.join(ROOT, "app", "src", "main", "AndroidManifest.xml"), encoding="utf-8").read()
    check("清单注册了 ArtifactProvider（产物分享）",
          "ArtifactProvider" in mf and "grantUriPermissions" in mf, "missing provider")
    # ArtifactProvider 依赖 Android API，按工程规矩不进纯 JVM 编译集（与 MainActivity/ChatUi 同例），
    # 只查文件与内容，不参与编译。
    ap = os.path.join(SRC, "ArtifactProvider.kt")
    check("ArtifactProvider 存在且只读+沙箱校验",
          os.path.isfile(ap) and "MODE_READ_ONLY" in io.open(ap, encoding="utf-8").read()
          and "canonicalFile" in io.open(ap, encoding="utf-8").read(), "provider 缺失或没有沙箱校验")
    ma = src("MainActivity.kt")
    check("产物预览与分享已实现",
          "showArtifactPreview" in ma and "showArtifactPreview(it)" in ma, "missing preview")
    # 真机反馈：设置拨开关、工作台查看/删除后整页重画弹回顶部，长列表没法用
    check("设置/工作台整页重画保持滚动位置（拨开关/查看/删除不再弹回顶部）",
          "settingsScroll" in ma and "workspaceScrolls" in ma
          and "fun restoreScroll" in ma and "fun rememberScroll" in ma
          and "if (workspaceShowing) workspaceScrolls[workspaceKey(workspaceFolder)] = rememberScroll()" in ma
          and "if (settingsShowing) settingsScroll = rememberScroll()" in ma
          and "restoreScroll(workspaceScrolls[" in ma, "missing scroll restore")
    # 真机反馈：设置页拨开关整页重画会闪一下（滚动救回来也看得见晃动）——
    # 改为登记各行值 TextView，值变化原地 refreshSettings()，不再整页重画
    check("设置值变化原地刷新不重画（各行值 TextView 登记 + settingValue 唯一来源）",
          "settingsValueViews" in ma and "private fun refreshSettings" in ma
          and "private fun settingValue" in ma
          and "if (settingsShowing) showSettings()" not in ma
          and "refreshSettings()" in ma, "settings still rebuilds on toggle")
    # 分享入口：SEND/SEND_MULTIPLE 全类型接住，onCreate+onNewIntent 双入口，URI 先拷后用。
    # 入口挂专属 ShareProxyActivity（中转 MainActivity），不挂 MainActivity——
    # vivo 分享面板会把桌面启动器 Activity 滤掉，挂上去面板里根本不出现（真机实录）。
    # filter 必须带 CATEGORY_DEFAULT：startActivity 派发隐式 intent 自动补 DEFAULT 再匹配，
    # 缺了=面板查询能看到、点击解析失败（真机实录：DSH Go 对照定位）。
    check("清单注册了分享中转页（SEND/SEND_MULTIPLE，全类型，带 DEFAULT 类别）",
          "ShareProxyActivity" in mf and 'android.intent.action.SEND"' in mf
          and "android.intent.action.SEND_MULTIPLE" in mf and 'android:mimeType="*/*"' in mf
          and mf.count('android.intent.category.DEFAULT') >= 2,
          "manifest missing share proxy filter or CATEGORY_DEFAULT")
    check("分享分流双入口（onCreate 冷启动 + onNewIntent 前台都接）",
          ma.count("maybeHandleShare(intent)") >= 2 and "private fun maybeHandleShare" in ma,
          "share intent not handled in both onCreate and onNewIntent")
    check("分享 URI 先拷后用（uploads 落盘 + 50MB 上限 + EXTRAS 消费防重放）",
          "SHARE_MAX_BYTES" in ma and '"uploads"' in ma and "intent.action = null" in ma
          and "getParcelableArrayListExtra" in ma
          and "setPendingImages" in ma and "setVoiceText" in ma,
          "share URI not copied before use / draft not attached")
    # 评审实锤两修：同名文件同毫秒覆盖；唯一 PDF 只存不读（视觉通道现成却不用）
    check("分享同名文件不互相覆盖（存储名带批内序号）",
          "share_${System.currentTimeMillis()}_${fi}_$safe" in ma and "var fi = 0" in ma,
          "same-name share files can overwrite each other")
    check("分享的唯一 PDF 直接走视觉通道（复用 renderPdf，混图时不顶掉待发区）",
          "renderPdf(stored, name)" in ma and "fileUris.size == 1 && picked.isEmpty()" in ma,
          "shared PDF stored but never read")
    # 分享文件卡片：正文改挂待发区，不再整段塞进输入框（2026-12-08 用户实报：
    # 分享一个 md，输入框里堆着全文）。全文进输入框 = 全文进用户消息，每轮重发、参与压缩。
    cu_sh = src("ChatUi.kt")
    check("分享文件正文不再拼进输入框（改走待发区 setPendingFiles）",
          "setPendingFiles(" in ma and "fileNote" not in ma
          and "val pendingFiles = ArrayList<Pair<String, String>>()" in ma,
          "share still dumps file text into the input box")
    check("分享随带的文字与路径备注不丢（text 在前，备注在后，一起进输入框）",
          "if (text.isNotEmpty()) bits.add(text)" in ma and "bits.addAll(shortNotes)" in ma,
          "shared EXTRA_TEXT dropped when files/images present")
    check("分享的正文总量有上限（超出的降级成路径备注）",
          "private val PENDING_TEXT_TOTAL_MAX = 96_000" in ma
          and "pendingChars + body.length <= PENDING_TEXT_TOTAL_MAX" in ma,
          "no total pending-text budget")
    check("分享空内容判定改用 bits（fileNote 已删，旧条件会误报）",
          "picked.isEmpty() && pendingFiles.isEmpty() && bits.isEmpty()" in ma,
          "empty-share toast still keyed on fileNote")
    check("待发区文件列表化（一份一张卡，✕ 只删自己）",
          "private val pendingFiles = ArrayList<PendingFile>()" in cu_sh
          and "fun setPendingFiles(files: List<PendingFile>)" in cu_sh
          and "private fun renderPendingFiles()" in cu_sh
          and "pendingFiles.remove(f)" in cu_sh,
          "pending files still single-slot")
    check("待发文件类型顶层可见（ChatUi 内部 private / internal 都会挡住公开方法）",
          "data class PendingFile(val name: String, val text: String)" in cu_sh
          and "internal data class PendingFile" not in cu_sh,
          "PendingFile not accessible from MainActivity")
    check("附件选择器仍是单选语义（选文件清图，选图清文件）",
          "setPendingFiles(listOf(PendingFile(name, extractedText)))" in cu_sh
          and "pendingFiles.clear()" in cu_sh and "pendingImages.clear()" in cu_sh,
          "single-select semantics lost")
    check("多文件正文逐份带标记（少一份标记，那份正文就堆进气泡）",
          'val fileBlock = files.joinToString("") {' in cu_sh
          and "【用户附上文件：${it.name}】" in cu_sh,
          "multi-file payload missing per-file marker")
    check("恢复历史按标记逐份裁正文，多文件名字全列",
          "content.split(marker)" in ma and "names.joinToString(\"、\")" in ma,
          "restored history keeps file bodies / shows only first name")
    # 产物阅读页：Markdown 渲染而不是原文一坨（Android 文件，静态检查）
    ar_path = os.path.join(SRC, "ArtifactReader.kt")
    ar = io.open(ar_path, encoding="utf-8").read() if os.path.isfile(ar_path) else ""
    check("产物阅读页存在（整页 Markdown 渲染）",
          "object ArtifactReader" in ar and "fun build(" in ar, "missing reader")
    check("阅读页渲染标题/引用/表格/代码/列表",
          all(k in ar for k in ["fun renderMarkdown", "tableBlock", "quoteBlock",
                                "codeBlock", "listBlock", "heading"]), "missing blocks")
    check("行内渲染：等宽 code / 加粗 / 链接上色",
          "BackgroundColorSpan" in ar and "ForegroundColorSpan" in ar and "StyleSpan" in ar,
          "missing inline spans")
    # 1.7.72 真机：精选 md 里写着 [原文](链接)，蓝是蓝了，点上去什么都不发生——
    # 上色只决定长相，能点还差一个可点 span + movement method（两样以前都没有）
    check("阅读页链接真能点（可点 span + 压住才接管触摸，不是只有品牌色）",
          "object : ClickableSpan()" in ar and "LinkTaps.open(widget.context" in ar
          and "LinkTaps.enable(this)" in ar and "URLSpan" not in ar,
          "reader link is color-only")
    check("阅读页四类块（段落/引用/列表/表格格）都挂链接入口",
          ar.count("LinkTaps.enable(this)") == 4,
          "reader enable count %d" % ar.count("LinkTaps.enable(this)"))
    check("非 Markdown 文件退回代码井",
          "looksMarkdown" in ar, "missing fallback")
    check("段落分支保证前进（#!/usr/bin/env 这类行不再死循环）",
          "if (blockish && buf.isNotEmpty()) break" in ar, "missing progress guard")
    check("代码/数据扩展名直接进代码井（.py/.json/.log 不猜 Markdown）",
          "isCodeFile" in ar and "CODE_EXT" in ar, "missing code ext")
    # 表格列宽：长内容列按权重瓜分屏宽时，短内容列会被压成一条竖缝（github-trending 翻过车）
    check("表格列宽有下限（窄列不再被压成竖缝，差价从宽列按比例扣）",
          "MIN_COL_DP = 72f" in ar and "deficit" in ar and "capacity" in ar,
          "missing column min-width floor")
    check("表格放不下时整卡进横向滚动（不压扁列，左右滑着看）",
          "HorizontalScrollView" in ar and "widthsDp.sum()" in ar,
          "missing horizontal fallback")
    check("表格列宽用定值像素（不再用 weight 按比例瓜分屏宽）",
          "px(widthsDp[c])" in ar and "WRAP_CONTENT, weights" not in ar,
          "still using weight-based column widths")
    check("阅读页整页盖在对话上，返回键先收",
          "artifactShowing" in ma and "closeArtifact" in ma
          and "if (artifactShowing) closeArtifact()" in ma, "missing page wiring")
    # 二进制产物真预览：PDF/图片渲染、pptx/docx/zip 提取正文、坏文件退说明卡
    bp_path = os.path.join(SRC, "BinaryPreview.kt")
    bp = io.open(bp_path, encoding="utf-8").read() if os.path.isfile(bp_path) else ""
    check("PDF 真预览（PdfRenderer 逐页渲染 + 页数上限）",
          "PdfRenderer" in bp and "ParcelFileDescriptor" in bp
          and "MAX_PDF_PAGES" in bp and "RENDER_MODE_FOR_DISPLAY" in bp, "missing pdf render")
    check("图片真预览（降采样解码防 OOM）",
          "BitmapFactory" in bp and "inSampleSize" in bp and "inJustDecodeBounds" in bp,
          "missing image render")
    ot_path = os.path.join(SRC, "OfficeText.kt")
    ot = io.open(ot_path, encoding="utf-8").read() if os.path.isfile(ot_path) else ""
    check("pptx/docx/zip 预览 = 解包提取正文（ZipFile + XML 段落正则 + 实体反转义）",
          "pptxToMarkdown" in ot and "docxToMarkdown" in ot and "zipToMarkdown" in ot
          and "ZipFile" in ot and "xmlUnescape" in ot and "&amp;" in ot, "missing office text")
    check("预览入口三路分发：pdf/图片 → 渲染，pptx/docx/zip → 提取，其余 → 说明卡",
          "BinaryPreview.build" in ma and "OfficeText.pptxToMarkdown" in ma
          and "OfficeText.docxToMarkdown" in ma and "OfficeText.zipToMarkdown" in ma
          and "BINARY_ARTIFACTS" in ma, "missing binary routing")
    check("Word 预览：整段全等宽的段落转代码围栏（isCodePara 判「所有 run」防正文夹行内码误伤），连续段落并进同一围栏",
          "isCodePara" in ot and "paraLines" in ot and "inFence" in ot, "missing code fence preview")

    # ---- Word 生成：docx_write（纯 JVM 手写 OOXML，和 pptx_write 同一套路）----
    dw_path = os.path.join(SRC, "DocxWriter.kt")
    dw = io.open(dw_path, encoding="utf-8").read() if os.path.isfile(dw_path) else ""
    wb_path = os.path.join(SRC, "Workbench.kt")
    wb = io.open(wb_path, encoding="utf-8").read() if os.path.isfile(wb_path) else ""
    # ---- PPT 改版（2026-11）：主题 + 版式两层 ----
    pw_path = os.path.join(SRC, "PptxWriter.kt")
    pw = io.open(pw_path, encoding="utf-8").read() if os.path.isfile(pw_path) else ""
    check("PPT 主题系统：6 套主题整组配套色 + 字体成对（不是换个强调色就完事），"
          "mist 色值与改版前一字不差（兼容断言盯着 14395B/4B67B4）",
          'PptxTheme("mist"' in pw and 'PptxTheme("ink"' in pw and 'PptxTheme("berry"' in pw
          and "14395B" in pw and "Georgia" in pw and "latinFont" in pw and "cjkFont" in pw,
          "pptx theme table broken")
    check("PPT 主题回落不报错、版式错误必须报错：颜色是口味（换色重来的代价小），"
          "layout 错了整页都是错的（性质不同）",
          "fun themeById(" in pw and "?: DEFAULT_THEME" in pw
          and '"BAD_LAYOUT"' in pw and "ex in LAYOUTS" in pw,
          "pptx theme/layout policy broken")
    check("PPT 真表格：graphicFrame 装 DrawingML a:tbl（打开能直接改数字），"
          "不是拿文本框画格子骗人",
          "<a:tbl>" in pw and "graphicFrame" in pw and "<a:tblGrid>" in pw
          and "firstRow" in pw and "bandRow" in pw,
          "pptx real table missing")
    check("PPT 图片安全：只收工作台内的 PNG/JPEG，越界/缺失/超大分别报 IMG_OUTSIDE/"
          "IMG_MISSING/IMG_TOO_BIG——别静默出空白页，也别把任意路径读进来",
          "IMG_OUTSIDE" in pw and "IMG_MISSING" in pw and "IMG_TOO_BIG" in pw
          and "IMG_FORMAT" in pw and "MAX_IMG_BYTES" in pw,
          "pptx image guard missing")
    check("PPT 版式上限：30 页封顶、stats/timeline/process/agenda 各自截断并写进 warn——"
          "上限要说出来，别悄悄吞内容",
          "MAX_SLIDES = 30" in pw and "TOO_MANY" in pw
          and 'warn.add("stats' in pw and 'warn.add("agenda' in pw,
          "pptx limits missing")
    check("pptx_write 透传 theme：Workbench 把主题参数交给 PptxWriter，返回 JSON 带回实际主题与版式清单",
          'PptxWriter.write(f, slides, args.optString("theme"' in wb
          and '"theme", base.label)' in pw and '"layouts", JSONArray(layouts))' in pw,
          "pptx theme passthrough missing")
    check("pptx schema：6 主题枚举 + 14 版式枚举 + stats/table/timeline/steps 字段全量暴露给模型",
          '"mist", "ink", "forest", "warm", "minimal", "berry"' in wb
          and '"cover", "section", "content", "stats", "two-col", "quote", "table", "image", "image-full", "timeline", "process", "compare", "agenda", "closing"' in wb
          and '"image_caption"' in wb and '"kicker"' in wb and '"footer"' in wb,
          "pptx schema incomplete")
    check("Word 生成：手写 OOXML（document/styles/numbering/core 一次打齐），零依赖零 android",
          "object DocxWriter" in dw and "word/document.xml" in dw
          and "word/styles.xml" in dw and "word/numbering.xml" in dw
          and "import android" not in dw, "missing docx writer")
    check("Word 生成：中文文档底子（A4 页幅、1.5 倍行距、首行缩进两字、标题带大纲级别）",
          "PAGE_W" in dw and 'w:line="360"' in dw
          and "firstLineChars" in dw and "outlineLvl" in dw,
          "missing docx layout defaults")
    check("Word 生成：项目符号走 numbering（真列表，不是手打 •）",
          "numPr" in dw and "abstractNum" in dw and "w:numFmt w:val=" in dw,
          "bullets should use numbering part")
    check("Word 生成：行内 **粗体** / `代码` 复用 Marked.inline，转成真 run 样式",
          "Marked.inline" in dw and "<w:b/>" in dw and "Consolas" in dw,
          "missing inline runs")
    # pPr / rPr 的子元素顺序是 OOXML schema 定死的：写反了 Word 弹「需要修复」，WPS 直接报错
    tseg = dw[dw.index("private fun titlePara"):dw.index("private fun headingPara")]
    qseg = dw[dw.index("private fun quotePara"):dw.index("private fun document")]
    check("Word 生成：标题区干净无装饰线（对照交付稿），引用块 pPr 按 schema 顺序（pBdr → spacing → ind）",
          "w:pBdr" not in tseg and tseg.index("w:spacing") < tseg.index("w:jc")
          and qseg.index("w:pBdr") < qseg.index("w:spacing") < qseg.index("w:ind"),
          "pPr child order broken")
    sseg = dw[dw.index("private fun subtitlePara"):dw.index("private fun codePara")]
    check("Word 生成：副标题黑色小字默认宋体（等线破折号字形断开像 --，宋体连续；灰大字像占位符）",
          "QUOTE_INK" not in sseg and 'st?.font ?: "宋体"' in sseg
          and "st?.size ?: 24" in sseg, "subtitle style off")
    check("Word 生成：hr 块（封面署名区与「摘要」之间的细黑分隔线）",
          "private fun hrPara" in sseg and '"hr", "rule", "separator"' in dw
          and "w:pBdr><w:bottom" in sseg, "missing hr block")
    check("Word 生成：indent:false 顶格段（「关键词：」行与「摘要」左边对齐）",
          'b.has("indent")' in dw and '!b.optBoolean("indent")' in dw,
          "missing indent flag")
    rseg = dw[dw.index("private fun runs"):dw.index("private fun titlePara")]
    check("Word 生成：run 的 color 只写一次（代码段配色先合并，重复元素是非法 XML）",
          rseg.count("<w:color w:val") == 1 and "val ink = if (seg.code)" in rseg,
          "duplicate color element")
    # 真机实录：附录源码被塞进 p 块，\n 被段落转义压成空格，交付稿缠成一坨
    check("Word 生成：code 块逐行等宽（一行一段、Consolas、单倍行距、tab 折 4 空格）",
          "private fun codePara" in dw and "private fun codeRun" in dw
          and 'w:ascii=\\"Consolas\\"' in dw and 'w:line=\\"260\\"' in dw
          and 'replace("\\t", "    ")' in dw, "missing code block")
    check("Word 生成：p 块里混进换行按行拆段（esc 会把 \\n 压成空格）",
          "for (ln in text.split('\\n'))" in dw, "p block does not split newlines")
    check("Word 生成：工具已接线（schema + 分发 + 转发白名单 + 产物卡 + 状态文案）",
          '"name": "docx_write"' in wb and '"docx_write" -> docxWrite' in wb
          and "benchNames" in src("PhoneTools.kt")
          and "docx_write" in src("AgentLoop.kt") and "docx_write" in src("FloatStatus.kt")
          and "生成 Word" in ma, "docx_write not wired")
    check("Word 生成：提示词让模型知道「要给人改的文档用 docx_write」",
          "docx_write" in src("PhonePrompt.kt") and "可编辑 .docx" in src("PhonePrompt.kt"),
          "prompt missing docx_write")
    check("Word 生成：schema 瘦身带钩子（审美规则归 doc-format 技能，schema 只留机制 + 入口）",
          'skill_load(\\"doc-format\\")' in wb, "schema missing doc-format hook")

    # ---- 附件：＋ 展开拍照/相册，选图后压成 data URL 发给模型 ----
    apk_path = os.path.join(SRC, "AttachPicker.kt")
    ap = io.open(apk_path, encoding="utf-8").read() if os.path.isfile(apk_path) else ""
    check("附件选择器：相机 + 相册，都不申请存储权限",
          "ACTION_IMAGE_CAPTURE" in ap and "ACTION_GET_CONTENT" in ap
          and "EXTRA_OUTPUT" in ap and "lastCameraUri" in ap, "missing picker intents")
    check("选图后压缩：降采样 + JPEG 质量 + base64 data URL",
          "inJustDecodeBounds" in ap and "inSampleSize" in ap and "MAX_DIM" in ap
          and "Bitmap.CompressFormat.JPEG" in ap and "Base64.encodeToString" in ap,
          "missing compress")
    check("相机输出走自己的可写 provider（不引 androidx，也不用申请权限）",
          "class DraftProvider" in io.open(os.path.join(SRC, "DraftProvider.kt"), encoding="utf-8").read()
          and "cn.wbphone.agent.drafts" in mf
          and "DraftProvider" in mf, "missing draft provider")
    cu_ = src("ChatUi.kt")
    ah_ = src("AgentHost.kt")
    al_ = src("AgentLoop.kt")
    check("＋ 弹出附件菜单（muse 式：拍照 / 相册 / 文件三项，图标+文字），展开时变 ✕",
          "attachMenu" in cu_ and "toggleAttach" in cu_ and 'item("拍照", 0, "拍照", onCamera)' in cu_
          and 'item("相册", 1' in cu_ and 'item("文件", 2' in cu_ and 'onFile' in cu_,
          "missing attach menu")
    check("待发附件：图片缩略图（可多选）/ 文件卡片（一份一张、可单独取消）+ 只发附件也能发",
          "setPendingImages" in cu_ and "setPendingFile" in cu_ and "clearPendingImage" in cu_
          and "pendingRow" in cu_ and "pendingFileList" in cu_ and "pendingCount" in cu_
          and 'if (text.isEmpty() && images.isEmpty() && files.isEmpty()) return' in cu_,
          "missing pending attachment")
    check("文件附件：正文只进模型的历史不进气泡，分隔标记供恢复历史时裁剪",
          "【用户附上文件：" in cu_ and 'onSend(display, images.ifEmpty { null }, payload)' in cu_,
          "missing file payload split")
    check("发送链路带图：ChatUi → MainActivity → AgentHost → AgentLoop 多模态 parts（多张）",
          "onSend: (String, List<String>?, String?) -> Unit" in cu_
          and "private fun send(text: String, images: List<String>? = null, filePayload: String? = null)" in ma
          and "fun ask(\n        text: String,\n        listener: AgentLoop.Listener,\n        images: List<String>? = null,\n        displayText: String? = null,\n        photoFiles: List<String> = emptyList(),\n    )" in ah_
          and "fun userContent(text: String, imageDataUrls: List<String>?)" in al_
          and '"image_url"' in al_, "image not wired")
    check("图片多选：相册 EXTRA_ALLOW_MULTIPLE + clipData 循环 + 张数上限",
          "EXTRA_ALLOW_MULTIPLE" in ap and "clipData" in ma
          and "MAX_ATTACH_IMAGES" in ma, "missing multi pick")
    check("相机/相册回调：onActivityResult 接住并压图",
          "onActivityResult" in ma and "AttachPicker.REQ_GALLERY" in ma
          and "AttachPicker.pick" in ma, "missing activity result")

    # ---- 文件附件：md/txt/代码/docx/pptx/pdf → 模型能读的内容 ----
    ft = src("FileText.kt")
    check("文件附件：按扩展名路由（text/docx/pptx/pdf/unsupported），纯 JVM",
          "fun route" in ft and "fun extract" in ft and '"pdf"' in ft
          and "import android" not in ft, "missing file routing")
    check("文件附件：docx/pptx 复用 OfficeText 抽 Markdown，抽不出字给一句人话",
          "OfficeText.docxToMarkdown" in ft and "OfficeText.pptxToMarkdown" in ft
          and "扫描件" in ft, "missing office reuse")
    check("文件附件：zip 走条目清单（复用 OfficeText.zipToMarkdown，不再落 unsupported）",
          '"zip" -> "zip"' in ft and "OfficeText.zipToMarkdown" in ft
          and "压缩包条目清单" in ft, "missing zip route")
    check("zip_unpack 工具：纯 JVM 解压（不依赖 shell/python 开关）+ zip-slip 防护 + 三道体积闸",
          '"zip_unpack"' in wb and "canonicalFile" in wb and "ZIP_MAX_TOTAL_BYTES" in wb
          and "ZipFile(" in wb, "missing zip_unpack")
    check("zip 附件落工作台 uploads/（dsh-Go 思路：给真文件让模型自己解，不给二手摘要）",
          'uploads' in ma and "zip_unpack" in ma and "AgentHost.workDir()" in ma,
          "zip attachment not in workspace")
    check("文件附件：正文 48000 字截断并注明，20MB 上游拒收",
          "MAX_CHARS = 48000" in ft and "MAX_BYTES" in ft and "只取了前" in ft,
          "missing file caps")
    check("文件选择器：ACTION_GET_CONTENT 全类型 + 拷进 cache（带文件名清洗和大小上限）",
          "fun fileIntent" in ap and "fun copyToCache" in ap and "fun displayName" in ap
          and "FileText.MAX_BYTES" in ap and "fun safeName" in ap, "missing doc picker")
    check("PDF 附件：PdfRenderer 渲染拼长图走视觉通道，超上限弹页码范围 + 每页页码角标",
          "PdfRenderer" in ma and "MAX_PDF_PAGES" in ma and "PDF_PAGE_WIDTH" in ma
          and "askPdfRange" in ma and "stampPageNo" in ma
          and "（共 $total 页）" in ma, "missing pdf rendering")
    check("PDF 页码解析：区间/单页/混写/全角/越界，纯 JVM 且有上限截取",
          "fun parsePages" in ft, "missing parsePages")
    check("历史恢复：带文件的用户消息裁掉正文留「含文件 xxx」",
          '【用户附上文件：' in ma and "substringBefore(marker)" in ma
          and "（含文件" in ma, "missing restore trim")
    check("发图/发文件不要求无障碍（纯附件不需要操控手机）",
          "!withAttachment && !accessibilityOn" in ma and "!withAttachment && !connected()" in ma,
          "image path still gated by accessibility")
    cu = src("ChatUi.kt")
    check("产物卡片已接入界面",
          "fun addArtifact" in cu and "onOpenArtifact" in cu, "missing card")
    # 并行多会话：每会话独立 Runtime，事件按会话过滤，每轮增量落盘
    ah = src("AgentHost.kt")
    check("每会话独立运行时（并行多对话的地基）",
          "class Runtime" in ah and "newCachedThreadPool" in ah
          and "fun isBusy" in ah and "fun runningSessionIds" in ah, "missing runtimes")
    check("任务结束落的是自己的会话盘（切走了也不丢）",
          "saveSession(rt.id)" in ah, "missing per-session save")
    check("界面事件按会话过滤，后台会话不串台",
          "sessionListener" in ma and "uiSession" in ma
          and "AgentHost.currentSessionId() == sid" in ma, "missing session filter")
    check("每轮结束增量落盘（闪退最多丢一轮）",
          "onTurnEnd" in ma and "AgentHost.saveSession(sid)" in ma, "missing incremental save")
    check("恢复历史后兜底扫一遍产物（压缩吃掉 tool 消息也有卡）",
          "revealMentionedArtifacts(answers.toString())" in ma, "missing restore sweep")
    al = src("AgentLoop.kt")
    # 真机实录（ACM 备考任务）：模型一回合发 task + web_search，说「同时」，
    # 串行执行让 task 独占 95 秒，搜索干等——「子代理慢」一半是这来的。
    check("同一回合多工具并行执行（白名单：task/搜索/抓取/列目录，其余一律串行保时序）",
          "val goParallel" in al and "PARALLEL_SAFE" in al
          and 'turn.toolCalls.all { it.name in PARALLEL_SAFE }' in al
          and "newFixedThreadPool" in al
          and "synchronized(listener) { listener.onSubProgress(note) }" in al,
          "missing parallel dispatch")
    check("并行时 onToolEnd 带上 args（同名工具交错跑，宿主不能靠「最后一次 start」猜归属）",
          "fun onToolEnd(name: String, args: JSONObject, result: String, ok: Boolean)" in al
          and "lastToolArgs" not in src("AgentHost.kt"), "onToolEnd pairing by shared state")
    check("fs_write/fs_edit 成功即发产物事件",
          "onArtifact(it)" in al and '"fs_edit"' in al, "missing emit")
    wb = src("Workbench.kt")
    check("fs_edit 转义兜底：模型把 / 过度转义成 \\/ 时，归一成普通斜杠再试（治连续 NO_MATCH 空转）",
          "fun unescapeSlash" in wb and 'contains("\\\\/")' in wb and "applyEdit" in wb,
          "missing escape-normalize fallback")
    check("fs_edit 兜底成功后在 note 里注明，帮模型改掉转义习惯",
          "已按普通 / 归一" in wb and "顺手清掉" in wb, "missing normalization note")
    check("fs_write 落盘前归一 content 里的 \\/（治 md 文件斜线污染，真案 27 处）",
          "val clean = unescapeSlash(content)" in wb, "missing write normalization")
    ar = src("ArtifactReader.kt")
    mk = src("Marked.kt")
    check("阅读页与聊天气泡渲染把 \\/ 按 CommonMark 显示成 /",
          'replace("\\\\/"' in ar and 'replace("\\\\/"' in mk, "missing render unescape")
    check("工作台预览读文件入口归一（显示+复制都干净）",
          'read.replace("\\\\/"' in ma, "missing preview unescape")
    check("JSON 转义警告只留 fs_edit 调用现场一处（代码侧已自动归一，冗余警告每轮白付 token）",
          "别写成 \\/" not in src("PhonePrompt.kt")
          and "别转义成" not in wb
          and "不用转义" in wb
          and "连败 2 次就整段重写" in src("PhonePrompt.kt"),
          "escape warning count wrong")
    check("清单声明了 <queries>（Android 11+ 包可见性）",
          "<queries>" in mf and "category.LAUNCHER" in mf,
          "queries=%s" % ("<queries>" in mf))

    print("\n== 界面：雾蓝一套 + dsh-Go 版式 ==")
    ui = src("Ui.kt")
    # 用户明确要求「不必六套主题色，仿照雾蓝那个就行」：色板里只能有一套强调色，
    # 且是 dsh-Go 的 mist 主色 #4B67B4（不是原来的紫 #4C5BD4）。
    check("主色换成雾蓝 #4B67B4（不再有紫 #4C5BD4）",
          "0xFF4B67B4" in ui and "0xFF4C5BD4" not in ui and "0xFF6A5AE0" not in ui,
          "brand=%s" % ("0xFF4B67B4" in ui))
    check("只保留一套主题（没有第二套强调色预设）",
          "daiqing" not in ui and "graphite" not in ui and "turquoise" not in ui,
          "发现多套主题残留")
    check("页面用竖向渐变而不是纯色铺底",
          "Orientation.TOP_BOTTOM" in ui and "fun screen(" in ui and "BG_TOP" in ui,
          "missing gradient")
    # 2026-11-20 按用户的观感反馈（对照 Muse 的分层建议）改版：
    # 雾蓝底保留，用户气泡改深蓝实底白字，助手正文进白卡片——三层分明，不再糊成一片。
    check("用户气泡是深蓝实底 + 白字（BUBBLE_ME，雾蓝底上对比分明）",
          "BUBBLE_ME" in ui and "0xFFFFFFFF" in cu,
          "bubble=%s" % ("BUBBLE_ME" in ui))
    check("助手正文住白卡容器 + 细描边（dressCard 挂底，富渲染在卡内多视图）",
          "Ui.solid(act, Ui.CARD, 18, Ui.CARD_LINE, 1)" in cu
          and "CARD_LINE" in ui
          and "private fun dressCard" in cu
          and "private fun renderRich" in cu,
          "assistant still bare on background")
    # 2026-11-20 第二轮：正文从「一坨 span」升级成 Muse 式多视图——
    # 列表项住浅灰子卡、代码块深底浅字、小标题独立加粗；折叠逻辑按 tag 认卡（不再要求 TextView）
    check("富渲染：列表子卡 + 代码深块 + 折叠按 AnswerRef 认卡容器",
          "CODE_BG" in ui and "CODE_BG" in cu
          and "spansOf" in cu
          and "renderRich(it)" in cu
          and "is ViewGroup" in cu,
          "rich render missing")
    # 2026-11-24 照豆包的代码块改：深色头条躺在代码块上，左边语言名右边「复制」
    # ——要代码的题以前得长按→选择文字拖半天，现在一键进剪贴板
    check("代码块头条：语言名 + 一键复制（Marked 收围栏语言，ChatUi 画头条）",
          "fenceLang" in mk and 'val lang: String = ""' in mk and "codeLang" in mk
          and "CODE_BAR" in ui and "CODE_BAR" in cu
          and "copyAnswer(code.text.toString())" in cu
          and 'b.lang.ifBlank { "代码" }' in cu,
          "code header/copy missing")
    # 2026-11-20 第三轮：分块不清的回答不再硬塞子卡——照 Muse 用浅灰细线分节，
    # 门牌（标题/加粗小标题/领句）前垫进节线，门牌带的子卡列表收尾回叙述再垫出节线
    check("富渲染分节：门牌识别 + Muse 式分节线 + 子卡只跟门牌",
          "fun isSectionHead" in cu and "fun drawSectionLine" in cu
          and "fun listBlock" in cu
          and "prevWasHead" in cu and "prevWasGrouped" in cu
          and "drawSectionLine(ref.inner)" in cu
          # 加粗领句收在冒号上的问答体段落（「**购汇费：**正文…」）也算门牌
          and 'after.startsWith("：")' in cu,
          "missing section dividers")
    check("提示词口径：结论先行 + 加粗小标题组织（旧版禁列表/大标题的口径已删）",
          "结论先行" in src("PhonePrompt.kt") and "加粗小标题" in src("PhonePrompt.kt")
          and "不用大标题和表格" not in src("PhonePrompt.kt"),
          "missing structure guidance")
    # 2026-11-24：作业题只要代码就别先用 python_run 算数值——用户自己会跑，
    # 工具来回 + 长思考把二十多秒烧在没意义的地方（对照豆包的秒答）
    check("提示词口径：要代码还是要结果先分清，纯代码题不先算数值",
          "要代码还是要结果" in src("PhonePrompt.kt")
          and "不要先用 python_run 把数值算一遍" in src("PhonePrompt.kt"),
          "missing code-vs-result rule")
    check("回答行距拉开到 1.72 档（dp(8) 附加行距，长文不硬追行）",
          "setLineSpacing(dp(8).toFloat(), 1f)" in cu,
          "line spacing unchanged")
    check("整轮工具收成一行（过程折叠）",
          "fun finishProcess" in cu and "正在干活" in cu and "ProcessGroup" in cu,
          "missing fold")
    check("整轮收工把工具行和中途说明收进一个折叠行（collapseTurn）",
          "fun collapseTurn" in cu and "turnPieces" in cu
          and "chat?.collapseTurn()" in ma
          and ma.count("view.collapseTurn()") >= 3,
          "过程行没收拢：用户要在一堆「已完成」里找答案")
    check("完成态照 dsh-Go 写成「✓ 已完成 · N 次工具调用」",
          "✓ 已完成" in cu and "次工具调用" in cu,
          "missing done wording")
    check("思考小结行也折进折叠行（· K 次思考）",
          "次思考" in cu and "p.tag !is ThinkRef" in cu
          and "turnPieces.add(t)" in cu and "turnPieces.add(v)" in cu,
          "thinking not folded")
    # 一轮只留一条思考行：硅基流动一条任务能想出几十段，一段一条会把回答挤出屏幕
    # （1.7.84 真机：318 条「已思考 X 字」）。整轮复用同一条，字数与耗时累加。
    check("同一轮的思考合并成一条（字数与耗时累加）",
          "private var turnThink" in cu and "private fun attachThink(" in cu
          and "thinkMs +=" in cu and "private fun forgetThink()" in cu,
          "思考又变成一段一条了")
    check("折叠只在跑的时候展开、结束收起",
          "expanded = false" in cu and "body.visibility = View.GONE" in cu,
          "missing collapse")
    # 真机闪退过一次：过程组的 chip 还挂在旧父容器上就 addView，ViewGroup 直接抛
    # IllegalStateException("The specified child already has a parent")。
    check("收拢时先把 chip 从旧过程组摘下来再挂新组（否则闪退）",
          "(e.parent as? ViewGroup)?.removeView(e)" in cu
          and "g.body.addView(e)" in cu
          and cu.index("(e.parent as? ViewGroup)?.removeView(e)") < cu.index("g.body.addView(e)"),
          "missing detach before reparent")
    check("空状态给出四条起点建议（点一下填进输入框）",
          "buildEmpty" in cu and "今天想让手机替你做什么" in cu and "fun fill(" in cu,
          "missing empty state")
    check("会话面板是底部升起的卡片（不是系统方角弹窗）",
          "Theme_Translucent_NoTitleBar" in ma and "Ui.BRAND_BG" in ma,
          "missing sheet")
    check("会话是左侧抽屉（dsh-Go 侧边栏：右侧两角大圆，不是底部面板）",
          "solidRadii(this, Ui.CARD, intArrayOf(0, dp(22), dp(22), 0))" in ma and "搜索对话" in ma,
          "missing side drawer")
    check("抽屉按「今天 / 昨天 / 更早」分组（todayStart 分界）",
          "fun todayStart" in ma and '"昨天"' in ma and '"更早"' in ma,
          "missing groups")
    check("抽屉里有搜索过滤与全/今天/更早 chips",
          "TextWatcher" in ma and '"全部"' in ma,
          "missing filter")
    check("抽屉底部「工作台 / 设置」纯文字入口（同字号同高度，无图标）",
          'Ui.text(this, "设置", 13.5f, Ui.INK, true)' in ma
          and "gearIcon" not in ui and "gearIcon" not in ma,
          "missing text settings")
    check("设置是整页自绘（分组卡片 + 图标徽章 + 返回键收页）",
          "fun settingsGroup" in ma and "fun settingsRow" in ma
          and "settingsShowing" in ma and "onBackPressed" in ma,
          "missing settings page")
    check("历史恢复时产物卡也跟着画回来",
          "view.addArtifact(p)" in ma, "missing artifact restore")
    check("答案里提到的产物会兜底补卡（不认识不存在路径）",
          "revealMentionedArtifacts" in ma and "hasArtifact" in cu
          and "isFile" in ma, "missing fallback")
    check("输入条是整根玻璃胶囊（28dp 全圆 + 圆形发送键）",
          "Ui.solid(act, Ui.GLASS, 28, Ui.GLASS_LINE, 1)" in cu and "Ui.circle(act, Ui.BRAND, 19)" in cu,
          "composer not floating")
    check("质感用半透明玻璃面而不是实心白（Ui 里有 GLASS 三档，且透明度压到 80/62/32）",
          "GLASS = 0xCCFFFFFF" in ui and "GLASS_SOFT = 0x9EFFFFFF" in ui and "GLASS_FAINT = 0x52FFFFFF" in ui,
          "missing glass tokens")
    check("模型 chip 贴顶栏最右，会话中右侧再挂 ✎ 新会话（空状态收起）",
          "newChatChip" in cu and "setSessionTitle" in cu
          and "0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f" in cu,
          "missing right-aligned model")
    check("会话胶囊宽度受权重约束，标题截断不把模型挤下屏幕",
          "maxLines = 1" in cu and "TruncateAt.END" in cu
          and cu.index("sessionName = Ui.text") < cu.index("modelChip = Ui.text"),
          "session pill unbounded")
    check("空状态四条建议竖着排满宽（不再 2×2）",
          "for ((label, prompt) in items)" in cu and "MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT" in cu,
          "suggestions not vertical")
    check("空状态五个入口去图标只留文字（工作台胶囊 + 四条建议）",
          '"▢ 工作台" not in cu and "for ((label, prompt) in items)" in cu'
          and "工作台 · 应用私有目录" in cu,
          "icons still present")
    check("界面品牌统一为「月溯」，不再有 WB 助手 / WB 标志残留",
          "月溯" in ui and "月溯" in ma and "月溯" in src("KeepAliveService.kt")
          and "WB 助手" not in ma and "WB 助手" not in cu
          and "WB 助手" not in src("KeepAliveService.kt")
          and 'text(ctx, "WB"' not in ui,
          "stale WB branding")
    check("空状态「当前模型」提示跟随切换（setModel 同步刷新 modelHint）",
          "modelHint" in cu and "selection.label" in cu
          and cu.index("modelHint?.text") > cu.index("modelHint = Ui.text"),
          "model hint hardcoded")

    # ---- 悬浮状态窗 ----
    fs = src("FloatStatus.kt")
    se = src("AgentSettings.kt")
    check("悬浮状态窗是 TYPE_APPLICATION_OVERLAY 小胶囊（读屏/截图/思考跟到别的应用上）",
          "TYPE_APPLICATION_OVERLAY" in fs and "canDrawOverlays" in fs
          and "正在读屏" in fs and "正在思考" in fs,
          "missing float window")
    check("悬浮窗默认开、有关闭开关、没授权时空转不崩",
          "floatOn" in se and "wanted" in fs and "floatOn" in fs,
          "missing toggle")
    check("任务开始挂窗、结束收窗（AgentHost 挂钩，多会话并行最后一个结束才收）",
          "FloatStatus.taskStart" in ah and "FloatStatus.taskEnd" in ah
          and "FloatStatus.status" in ah and "busy.remove" in fs,
          "missing lifecycle hooks")
    check("悬浮窗可拖动、点一下回对话页（拖过不算点击）",
          "updateViewLayout" in fs and "FLAG_ACTIVITY_REORDER_TO_FRONT" in fs
          and "dragged" in fs,
          "missing drag/click")
    check("顶栏四元素统一 40dp 高（☰/会话/模型/✎ 不再参差）",
          "0, dp(40), 1f" in cu and "WRAP_CONTENT, dp(40)" in cu,
          "heights not unified")
    check("工作台是整页文件浏览（点文件进阅读页，返回键收页）",
          "workspaceShowing" in ma and "buildWorkspacePage" in ma
          # 子目录页要把目录前缀补上再交给预览（根相对），否则文件夹里的文件点开必报「文件不见了」
          and "val relForOpen = if (folder.isNullOrEmpty()) rel else \"$folder/$rel\"" in ma
          and "showArtifactPreview(relForOpen)" in ma,
          "missing workspace page")
    check("工作台：每个文件带删除钮（44dp 热区 + contentDescription），确认后才删，删完好回列表",
          "confirmDeleteFile" in ma and 'contentDescription = "删除 $rel"' in ma
          and "删除这个文件？" in ma and "dp(44), dp(44)" in ma
          and "f.delete()" in ma and "showWorkspace(workspaceFrom)" in ma,
          "missing per-file delete")
    # ACM 押题实录：40 个字体子集把 PDF 压在下面，用户翻半天。成品置顶 + 文件夹白卡进子页钉住
    check("工作台分组：成品置顶 + 文件夹白卡点开进子目录页（无折叠）+ 其他文件垫底",
          "DELIVER_EXT" in ma and '"成品文件"' in ma and '"其他文件"' in ma
          and "workspaceFolder" in ma and "showWorkspaceAt(" in ma
          and "openFolders" not in ma
          and "fun fileRow(" in ma and "fun relOf(" in ma,
          "missing workspace grouping")
    # 单变量存滚动位置时，从子目录返回把子页的偏移量套到根目录上，列表会莫名上跳
    check("工作台滚动位置按层记账（根目录/各子目录各存一份，换层不串位）",
          "workspaceScrolls" in ma and "fun workspaceKey(" in ma
          and "fun renderWorkspace(" in ma and "workspaceScrolls[workspaceKey" in ma,
          "missing per-folder scroll memory")
    # ACM 押题实录：模型用 pypdf 抽文本「验证」内置 PDF，看到假乱码就弃用内置引擎，
    # pip 装 reportlab + 73MB 字体包 + fontTools 合并缺字形子集 → 第 3 页全是豆腐块
    check("pdf_write 预览图回传（PdfDoc 渲染前3页 + PhoneToolbox 编码 + 按工具分流说明文字）",
          "renderPreview" in src("PdfDoc.kt") and "preview_path" in src("PdfDoc.kt")
          and "fun previewOf(" in src("PhoneTools.kt") and "name == \"pdf_write\"" in src("PhoneTools.kt")
          and "不要按这张图报坐标" in src("AgentLoop.kt") and '"pdf_write" ->' in src("AgentLoop.kt"),
          "missing pdf preview loop")
    # 真机反馈：排版预览图在聊天里很突兀——只走模型视觉通道验收，不进界面
    check("pdf_write 预览图不展示给用户（ToolResult.showInChat=false + loop 判定）",
          "val showInChat: Boolean = true" in src("PhoneTools.kt")
          and "showInChat = false" in src("PhoneTools.kt")
          and "if (result.showInChat) listener.onImage(url)" in src("AgentLoop.kt"),
          "preview shown in chat")
    check("pdf_write 支持 code 块（等宽浅灰底，ACM 这类代码文档不再出走）",
          '"code", "pre", "codeblock"' in src("PdfDoc.kt") and "fun drawCode(" in src("PdfDoc.kt")
          and "code|table|image|pagebreak" in src("Workbench.kt"), "missing code block in pdf")
    check("python_run note 引导中间产物放 tmp/（工作台不被脚本塞满）",
          "放 tmp/ 子目录" in src("PyRuntime.kt"), "missing tmp hygiene note")
    # 真机实录：pip 失败构建残留常驻 var/tmp 堆到 250MB。每次跑 python 前按前缀清，
    # 用户口径：只清构建失败的（pip 前缀目录），别的临时文件不碰；15 分钟新鲜度防误删在跑的 pip
    check("python_run 前自动清理 pip 失败构建残留（只按 pip 前缀 + 新鲜度保护）",
          "fun cleanFailedPipResidue()" in src("PyRuntime.kt")
          and '"pip-install-", "pip-unpack-", "pip-build-env-", "pip-req-"' in src("PyRuntime.kt")
          and "15 * 60_000L" in src("PyRuntime.kt")
          and "cleanFailedPipResidue()" in src("PyRuntime.kt"),
          "missing pip residue cleanup")
    check("成品登记表：产物工具/用户文档登记，聊天只给成品出卡（中间脚本不再一屏刷卡）",
          "noteDelivery" in src("Workbench.kt") and "deliveriesFile" in src("Workbench.kt")
          and "fun isDelivered(" in src("Workbench.kt") and "isDelivered" in src("Toolbox.kt")
          and "toolbox.isDelivered(it)" in src("AgentLoop.kt"),
          "missing delivery registry")
    check("模型选择器是自绘底部弹层（不再用系统 AlertDialog）",
          "showModelPicker" in ma and "solidRadii(this, Ui.CARD, intArrayOf(dp(22)" in ma,
          "missing picker sheet")
    check("胶囊不用 elevation（半透明面+投影=硬灰边），边界靠玻璃描边；"
          "附件弹出菜单卡同理：描边划边界，不投阴影",
          "elevation" not in cu and "GLASS_LINE, 1" in cu
          and "card.elevation" not in cu_,
          "elevation still present")
    check("顶栏是一排悬浮胶囊（会话名 + 状态点收进胶囊）",
          "squareChip" in cu and "stateDot" in cu,
          "missing pill header")
    check("模型胶囊带 ✦ 前缀（照 dsh-Go 的模型 chip）",
          "✦ ${'{'}option.summary(){'}'} ⌄" in cu or '"✦ ' in cu,
          "missing spark")
    check("轮末操作行：答案下面有复制/分享",
          "ClipboardManager" in cu and "ACTION_SEND" in cu and "fun actionChip" in cu,
          "missing turn actions")
    check("回答长按菜单：竖排圆弧气泡五枚（复制/选择文字/引用/分享/从这里分叉），原文挂在 tag 上",
          "setOnLongClickListener" in cu and "fun showAnswerMenu" in cu
          and "选择文字" in cu and "引用" in cu and "分享" in cu and "从这里分叉" in cu
          and "v.tag as? AnswerRef" in cu and "fun menuBubble" in cu
          and "Ui.GLASS, 20, Ui.GLASS_LINE, 1" in cu
          and "回答操作" in cu,
          "missing long-press menu")
    check("选择文字：静态弹层里正文可选中，系统工具条负责复制（流式重渲染不打断选区）",
          "setTextIsSelectable" in cu and "renderMarked(body, raw)" in cu
          and "长按文字拖出选区" in cu,
          "missing selectable text sheet")
    # 自己的提问之前一行字都碰不得：想复用那句提示词只能手打第二遍
    bubble = cu.split("fun addUser", 1)[-1].split("\n    }", 1)[0]
    check("我的消息：长按用户气泡也能复制/拖选/引用（和回答同一套面板）",
          "fun showUserMenu" in cu and "fun showActionSheet" in cu
          and "showUserMenu(text)" in bubble and "setOnLongClickListener" in bubble
          and "我的消息" in cu and "填回输入框" in cu,
          "user bubble has no long-press actions")
    check("引用：原文压成 > 引用块填进输入框，超长截断不撑爆输入框",
          '"> $it"' in cu and "take(1200)" in cu and 'fill("$quoted' in cu,
          "missing quote into input")
    check("从这里分叉：按历史下标切前缀进新会话，原会话一字不动，切不到 tool 上",
          "fun forkFrom" in ah and "fun lastAnswerIndex" in ah
          and "SessionStore.prefixUpTo" in ah and "setCurrentSession(id)" in ah
          and "fun prefixUpTo" in src("SessionStore.kt")
          and "fun forkHere" in ma and "AgentHost.forkFrom" in ma
          and "onFork = { index, answer -> forkHere(index, answer) }" in ma,
          "missing fork wiring")
    check("分叉锚点：恢复历史时带下标，轮末把最后一条回答的下标钉到气泡上",
          "view.addAssistant(content, i)" in ma
          and "bindAnswerIndex(AgentHost.lastAnswerIndex())" in ma
          and "fun bindAnswerIndex" in cu,
          "missing fork anchor")

    # ---- 长期记忆（跨会话）----
    al_mem = src("AgentLoop.kt")
    ah_mem = src("AgentHost.kt")
    wb_mem = src("Workbench.kt")
    st_mem = src("AgentSettings.kt")
    ph_mem = src("PhonePrompt.kt")
    check("长期记忆：附在最后一条 user 消息上（不进 system，保前缀稳定）",
          "private val memory: (String) -> String" in al_mem
          and "extras.joinToString(\"\\n\\n\")" in al_mem
          and "private fun injectExtras" in al_mem
          and "EXTRAS_HEADER" in al_mem,
          "missing memory injection")
    check("长期记忆：每次请求现取（这一轮记下的下一轮就生效）+ 开关可关",
          "Memory.digest(workDir(), topic)" in ah_mem and "settings?.memoryOn == true" in ah_mem,
          "memory not refreshed per request")
    check("长期记忆：按本轮话题检索（不是无脑取最近 20 条）",
          "fun digest(dir: File, query: String = \"\"" in src("Memory.kt")
          and "private fun pick(all: List<String>, query: String, limit: Int)" in src("Memory.kt")
          and "fun relevance(entry: String, query: String)" in src("Memory.kt")
          and "memQuery = topicQuery()" in al_mem,
          "memory retrieval still recency-only")
    check("长期记忆：memory_save 工具走工作台，重复/空白拒绝",
          "memory_save" in wb_mem and "Memory.append(root" in wb_mem and "NOT_SAVED" in wb_mem
          and "benchNames" in src("PhoneTools.kt"),
          "missing memory tool routing")
    check("长期记忆：设置页有开关，默认开启",
          "var memoryOn" in st_mem and "KEY_MEMORY_ON, true" in st_mem
          and "\"长期记忆\"" in ma and "Memory.entries(dir).size" in ma,
          "missing memory setting")
    check("长期记忆：提示词讲清该记什么、不记什么",
          "memory_save 把一条事实写进长期记忆" in ph_mem
          and "不要记：一次性任务细节" in ph_mem
          and "以这一轮为准" in ph_mem,
          "missing memory rules")
    check("长期记忆：管理页能看清单、单条删、手动记、清空",
          "private fun showMemory()" in ma and "AgentHost.memoryEntries()" in ma
          and "AgentHost.forgetMemory(line)" in ma and "private fun askMemory()" in ma
          and "AgentHost.clearMemory()" in ma,
          "missing memory management page")
    check("长期记忆：单条删除只认整行（不做子串误伤）",
          "fun remove(dir: File, entry: String)" in src("Memory.kt")
          and "filterNot { it == entry }" in src("Memory.kt"),
          "remove must match whole line")
    check("设置页「长期记忆」点进去是管理页，不是直接翻转开关",
          "settingValue(\"长期记忆\")) { showMemory() }" in ma, "memory row still a bare toggle")
    mem_src = src("Memory.kt")
    mem_review = src("MemoryReview.kt")
    sched_mem = src("SchedulerService.kt")
    check("长期记忆：条目带类型标签（偏好/决定/兴趣/待办/事实），老条目按事实兼容",
          "fun tagOf(entry: String)" in mem_src and "fun dueOf(entry: String)" in mem_src
          and all(t in mem_src for t in ["偏好", "决定", "兴趣", "待办", "事实"]),
          "missing memory tags")
    check("长期记忆：用户说「记住…」当场写，不赌模型是否调 memory_save",
          "fun instruction(text: String" in mem_src and "Memory.instruction(userText)" in al_mem
          and "remember?.invoke(entry)" in al_mem and "remember = { entry ->" in ah_mem,
          "deterministic remember missing")
    check("长期记忆：会话边界复盘（模型挑 1–5 条带标签），不在每轮对话里跑",
          "object MemoryReview" in mem_review and "fun shouldReview" in mem_review
          and "MemoryReview.review" in ah_mem and "maybeReviewMemory" in ah_mem
          and "saveCurrentSession" in ah_mem and "memory-review.json" in ah_mem
          and "Memory.needsReview(workDir())" in ah_mem,
          "session review missing")
    check("长期记忆：复盘有三道闸（≥4 条新消息 / ≥30 分钟 / 会话不在跑）",
          "MIN_NEW_MESSAGES = 4" in mem_review and "MIN_GAP_MS = 30 * 60 * 1000L" in mem_review
          and "if (rt.busy) return" in ah_mem,
          "review gates missing")
    check("长期记忆：复盘提示词只要带标签条目，不记任务流水",
          "长期记忆整理器" in mem_review and "必须带类型前缀" in mem_review
          and "不记：一次性的任务步骤" in mem_review,
          "review prompt weak")
    check("定时任务结果：默认不写记忆，失败或命中兴趣/待办才写",
          "Memory.taskMemory" in sched_mem and "fun taskMemory" in mem_src
          and "fun interestHit" in mem_src and "if (!ok)" in mem_src,
          "scheduled memory still unconditional")
    check("进后台即会话边界：落盘并尝试复盘",
          "override fun onStop()" in ma and "AgentHost.saveCurrentSession()" in ma,
          "onStop hook missing")
    check("长期记忆：别名表（内置 + 工作台 aliases.md），检索前只追加不改写原文",
          "const val ALIAS_FILE" in mem_src and "fun aliases(dir: File)" in mem_src
          and "fun expandQuery(" in mem_src and "BUILTIN_ALIASES" in mem_src
          and "expandQuery(query, aliases(dir))" in mem_src
          and "expandQuery(text, aliases(dir))" in mem_src,
          "alias expansion missing")
    check("长期记忆：类型加权（偏好/决定 1.5、兴趣 1.2、问计划时待办 2.0）",
          '"偏好", "决定" -> 1.5' in mem_src
          and '"待办" -> if (askingPlan) 2.0 else 1.2' in mem_src
          and "PLAN_WORDS" in mem_src and "rel * REL_WEIGHT * typeWeight" in mem_src,
          "type weighting missing")
    check("长期记忆：分类型配额（每类最多占一半，卡住时补回、总数不缩水）",
          "val cap = maxOf(1, limit / 2)" in mem_src
          and "if (c >= cap) continue" in mem_src
          and "if (chosen.size < limit) for (i in order)" in mem_src,
          "per-type quota missing")
    check("长期记忆管理页：别名表入口（没有就点一下建模板）",
          "Memory.ALIAS_FILE" in ma and "已建 aliases.md" in ma,
          "alias entry missing")
    check("长期记忆：写文件加锁（复盘/保存/定时三路同时写不丢条目）",
          "private val writeLock = Any()" in mem_src
          and mem_src.count("synchronized(writeLock)") >= 6,
          "memory write lock missing")
    al_opts = src("AgentLoop.kt")
    check("摘要保留选项编号（只剥项目符号，不剥数字——提示词让保留就得真保留）",
          "BULLET_PREFIX" in al_opts and "NUM_PREFIX" in al_opts
          and "STEP_PREFIX" not in al_opts,
          "summary still strips numbering")
    check("待定选项账本：捕捉/认领清除/旧摘要继承 + 独立预算",
          "fun looksLikeOptions" in al_opts and "fun isSelection" in al_opts
          and "fun pendingBlock" in al_opts and "- 待选（尚未选定）：" in al_opts
          and "MAX_PENDING_OPTIONS = 4" in al_opts and "MAX_PENDING_OPTION_CHARS" in al_opts,
          "pending options ledger missing")
    # 2026-12-08 分页事故：指令被压进摘要，模型绕回上一个阶段还做了相反的事。
    check("压缩切点护住当前指令：切点不得落在最后一条真用户消息之后",
          "fun lastUserIndex()" in al_opts
          and "if (lastUser in 2 until tailStart) tailStart = lastUser" in al_opts
          and "if (isSummary(m)) continue" in al_opts
          # 挪到很靠前时区间只剩两三条，叫模型写摘要纯属浪费一次调用
          and "MIN_MODEL_SUMMARY_SPAN" in al_opts,
          "compaction cut still positional-only")
    check("待办任务账本：写/继承/渲染/清空四件齐",
          "val pendingTask: String" in al_opts
          and "fun looksLikeDone" in al_opts and "fun pendingTaskLine" in al_opts
          and '"- 待办（当前任务）："' in al_opts
          and "pendingTaskLine(t)?.let { pendingTask = it }" in al_opts,
          "pending-task ledger missing")
    check("摘要结尾话术点明「待办」是最新指令、要先做完",
          "「待办」是用户最新的一条指令" in al_opts,
          "SUMMARY_ENDING doesn't teach pending task")
    # 引擎自己塞的 user 消息（收尾提醒/续跑/截断重写）长得跟用户的话一模一样。
    check("引擎提醒不算用户的话：账本与切点都排掉，续跑话术抽成常量",
          "private val ENGINE_NOTES = setOf(" in al_opts
          and "fun isEngineNote" in al_opts
          and "if (role == \"user\" && isEngineNote(briefUserText(m))) continue" in al_opts
          and "if (isEngineNote(briefUserText(m))) continue" in al_opts
          and "const val CONTINUE_NUDGE" in al_opts
          and al_opts.count("继续做，从当前状态接着来") == 1,
          "engine notes still mistaken for user instructions")
    check("完成标记只认句首且不跟新指令（「好了，把封面也改一下」是新任务）",
          "val rest = s.removePrefix(hit)" in al_opts and "DONE_TAILS" in al_opts,
          "done marker too greedy")
    # 2026-12-08：上下文「动不动就出问题」不是压得不好，是**压不动**（保留区按条数、
    # 条数和字数脱钩）和**压不了**（真超窗口时 400 直接甩给用户）。下面这组锁住三层降级。
    cloud = src("CloudClient.kt")
    check("上下文溢出单独识别：纯 context length 报错不走 max_tokens 降级",
          "class ContextOverflow" in cloud
          and "isContextOverflow(code, body)" in cloud
          and "throw ContextOverflow(body.take(300))" in cloud
          # 输出上限的报错必带 max_tokens，输入超长的常常不带——旧实现认的正好是反的
          and 'b.contains("context length") && !b.contains("max_tokens")' in cloud,
          "context overflow still falls into the generic 4xx")
    check("上下文溢出：捕获后砍历史重发一次，不把 HTTP 400 甩给用户",
          "catch (e: ContextOverflow)" in al_opts
          and "forceTrim()" in al_opts and "overflowTrimmed" in al_opts
          and "turns -= 1" in al_opts,
          "no L2 recovery path")
    check("L2 强制裁剪：留摘要 + 尾部完整轮次，守 tool 配对，最后才硬截单条",
          "fun forceTrim" in al_opts and "fun hardCapWorstTool" in al_opts
          and "FORCE_TRIM_TAIL" in al_opts and "FORCE_TRIM_TOOL_CHARS" in al_opts
          and 'while (start > 1 && history.optJSONObject(start)?.optString("role") == "tool") start--' in al_opts,
          "forceTrim may split a tool pair")
    check("L0 占位只改发出去的副本：本体与失败结果都不动",
          "fun shrinkToolCopy" in al_opts and "fun isFailedTool" in al_opts
          and 'i < l0From && m.optString("role") == "tool" && !isFailedTool(m)' in al_opts
          and "JSONObject(m.toString())" in al_opts,
          "L0 mutates history or swallows failures")
    check("L0 按结构截：ok/code/path 元信息保留，不是整条换纯文本",
          "fun shrinkJson" in al_opts and "L0_FIELD_CHARS" in al_opts
          and "L0_KEEP_TOOL_FULL = 4" in al_opts and "_omitted" in al_opts,
          "L0 placeholder loses metadata")
    check("压缩判断用「实际发出去多少」，不是「本体多大」；阈值按当前模型窗口算",
          "fun sentChars" in al_opts and "if (sentChars() < compactAt) return" in al_opts
          and "CompactionPolicy.compactAtChars(client.contextTokens, COMPACT_AT_CHARS)" in al_opts,
          "compaction still keyed on raw history size / fixed threshold")
    check("保留区按体积算：攒够预算就停，不再固定 8 条（预算跟着窗口走）",
          "acc >= keepTailBudget" in al_opts and "acc += messageChars(m)" in al_opts
          and "CompactionPolicy.keepTailBudget(compactAt)" in al_opts
          and "history.length() - KEEP_TAIL)" not in al_opts,
          "tail still picked by message count")
    check("tool_calls 与 tool 消息必须成对：并行补失败结果 + 发请求前兜底自愈",
          "healOrphanToolCalls()" in al_opts and "PARALLEL_FAILED" in al_opts
          and "TOOL_LOST" in al_opts and "results[idx] ?: failedTool(" in al_opts
          and "healOrphanToolCalls()\n        val keep" in al_opts,
          "tool pairing heal missing")
    check("每早简报：纯代码攒（过期待办 > 今天到期 > 兴趣×热榜），没有值得说的就不推",
          "object Briefing" in src("Briefing.kt")
          and "fun compose(" in src("Briefing.kt")
          and "已过期（原定" in src("Briefing.kt")
          and "今天到期：" in src("Briefing.kt")
          and "MAX_LINES = 3" in src("Briefing.kt"),
          "briefing rules missing")
    check("每早简报：调度里走独立分支，不占租约、不按屏幕状态、不调模型",
          "if (task.id == Briefing.TASK_ID)" in src("SchedulerService.kt")
          and "fun runBriefing(" in src("SchedulerService.kt")
          and "BriefingRunner.push" in src("SchedulerService.kt"),
          "briefing branch missing")
    check("每早简报：通知用独立 id、多行可展开（不覆盖任务完成通知）",
          "fun notifyEvent(" in src("KeepAliveService.kt")
          and "BigTextStyle" in src("KeepAliveService.kt")
          and "NOTIFY_ID" in src("Briefing.kt"),
          "notification reuse missing")
    check("每早简报：默认关，开关就是任务卡（能改时间、能删），已有时间不被开关重置",
          "sp.getBoolean(KEY_BRIEF_ON, false)" in src("AgentSettings.kt")
          and "BriefingRunner.sync" in ma
          and "cur?.time?.takeIf" in src("BriefingRunner.kt"),
          "briefing switch missing")

    # ---- 技能包（工作台 skills/*.md 按需加载）----
    sk = src("Skill.kt")
    ah_sk = src("AgentHost.kt")
    check("技能包：工作台 skills/*.md，frontmatter 解析 + 无头部时降级",
          'const val DIR = "skills"' in sk and "splitFrontMatter" in sk
          and 'startsWith("# ")' in sk and "safeName" in sk,
          "missing skill parser")
    check("技能包：索引只给「名字/用途/什么时候用」，正文按需取（渐进披露）",
          "fun index(" in sk and "skill_load(name)" in sk and "MAX_INDEX_DESC" in sk
          and "命中才加载" in sk,
          "missing progressive disclosure")
    check("技能包：8 个内置技能，首次全种、升级只补新增（删了不长回来）",
          "BUILTIN_COUNT = 8" in sk and '".seeded"' in sk and "SEED_VERSION" in sk
          and "NEW_SEEDS" in sk and "fun install(" in sk,
          "missing seeder / seed version")
    check("技能包：版本化播种（老用户升级也能拿到新技能，但删掉的不复活）",
          "seeded >= SEED_VERSION" in sk and "name !in NEW_SEEDS" in sk,
          "seeding is not versioned")
    # 搬来的 4 个技能：内容 adequacy 靠人读，格式与长度靠断言兜住
    for sname in ["doc-format", "slides", "doc-coauthor", "skill-craft"]:
        check("内置技能 %s 存在且带触发条件" % sname,
              ('"%s" to """' % sname) in sk and "when:" in sk,
              "missing builtin %s" % sname)
    check("doc-format 有交付稿样式规则（别手搓 / 封面克制副标题可选 / hr 分隔线 / 摘要不编号 / 全文黑字 / table 块 / code 块 / 模板优先）",
          "别手搓" in sk and "封面克制" in sk and "摘要不编号" in sk
          and "之间不再堆正文段" in sk and "可有可无" in sk and "hr 块" in sk
          and "indent:false" in sk and "全文黑字" in sk
          and "table 块" in sk and "code 块" in sk and "模板优先" in sk, "缺生成约束")
    # 种子版本只在「新增内置」或「改了受管技能正文」时升；断言下限而不是等号，
    # 免得每次升版都要改测试（技能包 2.0 升到 8：skill-craft 补了带工具包的写法）
    import re as _re
    _seed = _re.search(r"SEED_VERSION\s*=\s*(\d+)", sk)
    check("受管技能随版本覆盖（否则老用户永远读到旧规则）",
          (_seed is not None and int(_seed.group(1)) >= 8)
          and "name !in NEW_SEEDS) continue" in sk,
          "升级不会覆盖受管技能")
    check("搬来的技能都写了 desc（索引里只有这一句）",
          sk.count("desc:") >= 8, "desc count %d" % sk.count("desc:"))
    check("技能正文里没有 $（Kotlin raw string 模板风险）",
          "$" not in sk.split('val BUILTIN: List<Pair')[1] if 'val BUILTIN: List<Pair' in sk else False,
          "")
    check("技能包：正文有长度上限并明说已截断",
          "MAX_BODY_CHARS" in sk and "已截断到" in sk,
          "missing body cap")
    check("技能包：skill_load 走工作台、不过审批闸门（工作台工具统一按 schema 名单路由）",
          "benchNames" in src("PhoneTools.kt")
          and '"skill_load" -> skillLoad' in wb_mem,
          "missing skill routing")
    check("技能包：点一行看正文，「已启用」才是开关（两个动作别挤在一起）",
          "private fun showSkillText(" in ma and "row.setOnClickListener { showSkillText(item) }" in ma
          and "AgentHost.toggleSkill(item.name)" in ma and "Skill.body(item)" in ma,
          "skill row still toggles on tap, no body viewer")

    # ---- 审批悬浮卡：Agent 在别的应用里干活时，确认框浮在那个应用上 ----
    ao = src("ApprovalOverlay.kt")
    au_ = src("ApprovalUi.kt")
    asheet = src("ApprovalSheet.kt")
    check("审批悬浮卡：系统悬浮窗（TYPE_APPLICATION_OVERLAY）+ 卡外触摸透传，浮在目标应用上点确认",
          "object ApprovalOverlay" in ao and "TYPE_APPLICATION_OVERLAY" in ao
          and "FLAG_NOT_TOUCH_MODAL" in ao and "FLAG_NOT_FOCUSABLE" in ao,
          "missing overlay approval card")
    check("审批降级：没悬浮窗权限时退回 App 内弹层（showPrompt 先试 overlay）",
          "ApprovalOverlay.show" in au_ and "showPrompt" in au_ and "dismissPrompt" in au_,
          "missing overlay fallback wiring")
    check("审批引导：App 内弹层里给出开悬浮窗的入口（一劳永逸的出路标）",
          "ApprovalOverlay.permitted" in asheet and "openPermissionPage" in asheet
          and "悬浮窗" in asheet,
          "missing overlay permission hint")
    check("审批卡对无障碍隐藏（Agent 读屏不该读到自己弹出的确认卡）",
          "IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS" in ao,
          "approval card leaks into accessibility tree")
    # 曾经的真实故障：show() 在主线程调用 dismiss()，而 dismiss 无条件 main.post，
    # 「删卡片」排到 addView 之后 → 卡片刚挂上就被摘掉，界面空白 + 闸门干等超时。
    check("审批卡：摘卡片必须主线程内联，不能异步投递（否则刚挂上就被自己删掉）",
          "fun onMain" in ao and "Looper.myLooper() == Looper.getMainLooper()" in ao
          and "detachNow" in ao and "fun dismiss() = main.post" not in ao,
          "dismiss still posts async, card will be removed right after addView")
    check("审批卡宽度给死（WRAP_CONTENT 套 MATCH_PARENT 子控件可能量成 0 宽）",
          "widthPixels - (28 * d).toInt()" in ao,
          "overlay width not pinned")
    check("审批保底：卡片 1.5 秒没挂上也退回 App 内弹层，不让用户对着空气等超时",
          "postDelayed" in au_ and "1.5s, fall back to in-app sheet" in au_
          and "ApprovalOverlay.isShowing()" in au_,
          "missing approval visibility watchdog")
    a11y = src("PhoneAccessibilityService.kt")
    check("当前应用判定忽略本包（悬浮卡浮着时不会被误判成「离开了目标应用」）",
          "fromRoot != packageName" in a11y and "lastPackage.ifEmpty" in a11y,
          "currentPackage may return own package")
    pr = src("PhonePrompt.kt")
    check("提示词：审批通过后先读屏再继续，不把「重开应用」当默认反应",
          "审批通过后**不要重开应用**" in pr and "先 phone_read_screen 确认还在原页" in pr,
          "prompt still encourages reopening app after approval")
    check("设置页有「审批悬浮卡」授权行（和悬浮状态窗分开，关状态窗不影响审批）",
          '"审批悬浮卡"' in ma and "ApprovalOverlay.permitted(this)" in ma,
          "missing approval overlay settings row")
    check("技能包：同一轮重复加载只回「已加载」，不再塞一遍正文",
          "loadedSkills" in wb_mem and "already_loaded" in wb_mem,
          "missing load dedupe")
    check("技能包：任务开始清「已加载」标记（新历史不能拿到空壳）",
          "workbench?.beginTask()" in src("PhoneTools.kt")
          and "fun beginTask()" in wb_mem and "loadedSkills.clear()" in wb_mem,
          "missing per-task reset")
    check("技能包：名单每轮现取、关掉就不注入",
          "skills: () -> String" in al_mem
          and "settings?.skillsOn == true" in ah_sk
          and "Skill.index(workDir()" in ah_sk,
          "index not refreshed")
    check("技能包：设置页能看清单、逐个开关",
          "fun showSkills" in ma and "AgentHost.toggleSkill" in ma
          and "var skillsOn" in st_mem and "disabledSkills" in st_mem,
          "missing skills settings")
    check("技能包：提示词讲清「命中才加载、给的是方法不是答案」",
          "尾部技能清单命中才 skill_load" in ph_mem and "技能给的是**方法**不是答案" in ph_mem
          and "用户优先" in ph_mem,
          "missing skill prompt rules")
    # ---- 技能包 2.0：目录形态 + 工具注册（能力外接方案第一期）----
    check("技能包：目录形态（SKILL.md + tools.json）与平铺 md 并存",
          "fun parsePackage" in sk and '"SKILL.md"' in sk and '"tools.json"' in sk
          and "it.name.endsWith(\".md\", ignoreCase = true)" in sk,
          "missing package format")
    check("技能包：权限声明缺失就装不上（带工具却没 permissions → 拒绝并说清）",
          "NO_PERMS" in wb_mem and "hit.blocked" in wb_mem
          and "perm" in sk.lower() and "declared" in sk,
          "missing permission gate")
    check("技能包：工具注册进当轮工具表（上限 + 重名不劫持内置）",
          "registerSkillTools" in wb_mem and "MAX_LOADED_TOOLS" in sk
          and "benchToolNames" in wb_mem and "tools_skipped" in wb_mem,
          "missing dynamic tool registration")
    check("技能包：工具表每轮重算（skill_load 注册的工具下一轮就要出现）",
          "val tools = toolbox.schemas()" in al_mem
          and al_mem.index("maybeCompact") < al_mem.index("val tools = toolbox.schemas()"),
          "tool schemas computed once per task")
    check("技能包：工具执行走 python_run 环境（参数 JSON 作 argv[1]，脚本限定包目录）",
          "fun runSkillTool" in wb_mem and "listOf(args.toString())" in wb_mem
          and "startsWith(pkg.path + File.separator)" in wb_mem and "PYTHON_OFF" in wb_mem,
          "missing skill tool execution")
    check("技能包：工具名去重（重名让 API 400，内置优先）",
          "val names = HashSet<String>()" in src("PhoneTools.kt")
          and "if (n.isEmpty() || !names.add(n)) continue" in src("PhoneTools.kt"),
          "duplicate tool names not deduped")

    # ---- MCP 外部工具服务（能力外接方案第二期）----
    mc = src("McpClient.kt")
    check("MCP：只做 HTTP 传输、带会话头与协议版本（Android 无 stdio 生态）",
          "HttpURLConnection" in mc and "MCP-Session-Id" in mc
          and "MCP-Protocol-Version" in mc and "PROTOCOL_VERSION" in mc,
          "mcp transport incomplete")
    check("MCP：握手失败说人话并隔离（一个服务挂了不拖累别的）",
          "服务没响应 initialize" in mc and "loadConfig" in mc and "MAX_SERVERS" in mc,
          "mcp connect failure not isolated")
    check("MCP：凭证请求头永不进日志（headers 可能有 token）",
          "永不打印请求头" in mc and "extraHeaders" in mc,
          "mcp headers may leak to logs")
    check("MCP：注册名带前缀消毒（服务工具名是不可信输入，不能撞内置）",
          "registeredName" in mc and "mcp_" in mc and "MAX_TOOLS" in mc,
          "mcp tool name sanitize missing")
    check("MCP：接入动态工具表 + PhoneToolbox 路由放行（技能工具翻过的车）",
          "hasMcpTool" in wb_mem and "hasMcpTool" in src("PhoneTools.kt")
          and "runMcpTool" in wb_mem and "tools/call" in mc,
          "mcp routing missing")
    check("MCP：开关默认关且只有用户能拨（模型能写 mcp.json，不能自己连）",
          'KEY_MCP_ON = "mcp_on"' in st_mem and "var mcpOn" in st_mem
          and "mcpEnabled = { settings?.mcpOn == true }" in src("AgentHost.kt")
          and "fun toggleMcp" in ma and '"MCP 服务"' in ma,
          "mcp toggle gate missing")
    check("MCP：每服务启用名单（mcp.json 是库存，模型加新服务只是存着、连不上）",
          "var mcpAllowed" in st_mem and 'KEY_MCP_ALLOWED = "mcp_allowed"' in st_mem
          and "mcpAllowed = { name ->" in src("AgentHost.kt")
          and "mcpAllowed" in wb_mem and "onMcpSelectionChanged" in wb_mem
          and "fun showMcp" in ma and "fun toggleMcpServer" in src("AgentHost.kt"),
          "mcp per-server gate missing")

    # ---- 人情味开关（语气段走 extras 通道，不进 system）----
    check("人情味：语气段常量独立于 system 正文（开关切换不动前缀缓存）",
          "const val WARM_TONE" in ph_mem and "先接住情绪" in ph_mem
          and "共情不表演" in ph_mem,
          "missing warm tone text")
    check("人情味：loop 有 tone 注入源、有专属分隔头（行为指令≠背景资料）",
          "private val tone: () -> String" in al_mem and "TONE_HEADER" in al_mem
          and "toneText.isNotBlank()" in al_mem,
          "missing tone channel")
    check("人情味：宿主按开关注入，关掉整段不出现",
          "settings?.emotionOn == true" in ah_sk and "PhonePrompt.WARM_TONE" in ah_sk,
          "missing host gating")
    check("人情味：设置项默认关、设置页有开关行",
          "var emotionOn" in st_mem and "KEY_EMOTION_ON = \"emotion_on\"" in st_mem
          and '"人情味"' in ma and "settings.emotionOn = !settings.emotionOn" in ma,
          "missing emotion settings")

    # ---- 聊天气泡 Markdown 渲染 ----
    cu = src("ChatUi.kt")
    check("气泡渲染：流式期间整段重渲染，星号一对上就变粗体",
          "openRaw" in cu and "ref.raw.append(delta)" in cu
          and "renderMarked(ref.body, ref.raw.toString())" in cu,
          "missing streaming render")
    check("气泡渲染：标题相对字号（正文字号变了标题跟着走）",
          "RelativeSizeSpan(" in cu and "b.level <= 1) 1.24f" in cu,
          "missing heading sizes")
    check("气泡渲染：列表用悬挂缩进（折行对齐文字不对齐圆点）",
          'LeadingMarginSpan.Standard(0, dp(15))' in cu and '"•  "' in cu,
          "missing list indent")
    check("气泡渲染：lastAnswer 留的是原文，复制/分享出去的仍是 Markdown",
          "openRaw?.toString()?.takeIf { it.isNotBlank() }?.let { lastAnswer = it }" in cu,
          "missing raw lastAnswer")
    check("气泡渲染：新会话清 openRaw，防串到下一轮",
          "openRaw = null" in cu,
          "missing raw reset")
    check("气泡渲染：解析与渲染分层（Marked 纯 JVM，不 import android）",
          "package cn.wbphone.agent" in src("Marked.kt")
          and "import android" not in src("Marked.kt"),
          "Marked must stay android-free")
    # 2026-11-19 真机：GitHub 榜单四列表格每行裸奔成段落，管道符和 ---: 铺满气泡
    check("气泡渲染：Markdown 表格收成紧凑行（表头加粗，数据行首列加粗，分隔行扔掉）",
          '"table"' in mk and "isSepRow" in mk and "boldAll" in mk
          and '"table" ->' in cu,
          "missing table block")
    check("气泡渲染：显式链接 [文字](url) 剥成可点文字，裸 URL 不自动识别",
          'Regex("\\\\[([^\\\\[\\\\]]*)\\\\]\\\\(([^\\\\s)]+)\\\\)")' in mk and "seg.link" in cu,
          "missing inline link")
    # LinkMovementMethod 会吞掉整个 TextView 的触摸，长按菜单（复制/分享/引用）跟着废
    # 1.7.72：判定抽进 LinkTaps，聊天与阅读页共用一份——抄两份必然分叉，
    # 真机事故就是「流式能点、跑完换装后点不了」和「阅读页只有颜色没有点击」
    lt = src("LinkTaps.kt")
    check("链接触摸判定只有一份（压住链接才接管，长按菜单不被吞）",
          "object LinkTaps" in lt
          and "getSpans(off, off, ClickableSpan::class.java)" in lt
          and "class LinkOnlyMovement" not in cu,
          "link touch filter missing/duplicated")
    check("有链接才挂 movement method（没链接的正文保持原样手势）",
          "fun enable(tv: TextView): Boolean" in lt
          and "getSpans(0, s.length, ClickableSpan::class.java).isEmpty()) return false" in lt,
          "enable() must skip link-free text")
    # 模型写的链接常是 www.xx.com 或裸域名：直接 ACTION_VIEW 是「没有应用可打开」，
    # 用户看到的就是点了没反应——必须补 scheme
    check("点链接前补 scheme（www./裸域名也打得开），失败给提示",
          'url.startsWith("http://")' in lt and '"https://$url"' in lt
          and "打不开这个链接" in lt,
          "missing scheme normalize / fallback toast")
    # 富渲染是「换个长相」，不是「换个能点性」：h/quote/p/list 每个都可能带链接
    check("富渲染换装后链接仍可点（标题/引用/段落/列表项四处都挂）",
          cu.count("LinkTaps.enable(this)") == 4 and "LinkTaps.enable(tv)" in cu,
          "renderRich misses enable: %d" % cu.count("LinkTaps.enable(this)"))
    # 思考块展开：收起只是折叠不是销毁，用户要能回看「它当时在想什么」
    check("思考块：收起时全文留在 ThinkRef 里（点击可展开回看）",
          "class ThinkRef" in cu and "toggleThinking" in cu
          and "expandThinking" in cu and "collapseThinking" in cu,
          "missing thinking expand/collapse")
    check("思考块：收起行带展开提示箭头，展开后左对齐铺全文",
          "▸ " in cu and "▾ " in cu and "Gravity.START" in cu,
          "missing expand affordance")
    # 展开一次就是几十行。如果顺手 scrollDown()，用户会被从自己点的那一行甩到页面末尾
    toggler = cu.split("private fun toggleThinking", 1)[-1].split("\n    }", 1)[0]
    check("思考块：展开/收起锚定原位置，不跳到页面最底",
          "addOnLayoutChangeListener" in toggler and "scrollDown()" not in toggler
          and "v.top - scroll.scrollY" in toggler,
          "toggle must keep scroll anchor")
    check("思考块：clear() 重置思考块引用（切会话后不往脱离的 view 里写字）",
          cu.count("thinkView = null") >= 2,
          "thinkView reset count %d" % cu.count("thinkView = null"))

    # ---- 语音（输入走讯飞听写 API、朗读走系统 TTS，都不经过 chat 网关）----
    vi = src("VoiceIn.kt")
    ia = src("Iat.kt")
    vo = src("VoiceOut.kt")
    check("语音输入：讯飞听写流式 API，自己录音（AudioRecord 16k 单声道）+ 中间结果回调",
          "AudioRecord" in vi and "Iat.SAMPLE_RATE" in vi and "AudioFormat.CHANNEL_IN_MONO" in vi
          and "cb.onPartial" in vi and "cb.onFinal" in vi,
          "missing IAT recording")
    check("语音输入：识别完只填输入框、不自动发送（改一个字再发）",
          "不自动发送" in vi and "fun onFinal" in vi,
          "missing no-autosend note")
    check("语音听写协议层：纯 JVM（无 android import），鉴权/帧/解析齐全",
          "import android" not in ia
          and "HmacSHA256" in ia and "fun authUrl" in ia
          and "fun startFrame" in ia and "fun endFrame" in ia and "fun parseReply" in ia
          and "fun clientFrame" in ia and "fun readFrame" in ia,
          "Iat.kt must stay android-free and complete")
    check("语音听写音频规格：16kHz/16bit/单声道，40ms 1280 字节一帧，静音 vad 自动收尾",
          "SAMPLE_RATE = 16000" in ia and "CHUNK_BYTES = 1280" in ia and "VAD_EOS_MS" in ia,
          "wrong audio spec")
    check("语音朗读：先过 VoiceText 再去记号 + 截断",
          "VoiceText.clip(VoiceText.toSpeech(markdown))" in vo,
          "missing speech text pipeline")
    check("语音朗读：异步就绪，先挂起再念（不用点第二次）",
          "pending = body" in vo and "pending?.let" in vo,
          "missing pending speak")
    check("语音朗读：念完回报主线程，按钮能复位",
          "UtteranceProgressListener" in vo and "act.runOnUiThread" in vo,
          "missing done callback")
    check("语音朗读：引擎/语音包缺失时说人话",
          "没有可用的语音引擎" in vo and "中文语音包" in vo,
          "missing tts fallback message")
    check("语音接线：麦克风按钮（Canvas 描边话筒，不用 emoji 🎤）+ 朗读按钮 + 轮末自动朗读",
          "class MicIconView" in cu and "micButton.listening = on" in cu
          and "🎤" not in cu and "fun setListening" in cu and "🔊 朗读" in cu
          and "settings.voiceOn" in ma and "speakAnswer" in ma,
          "missing voice wiring")
    # 清单不在 SRC 目录下，单独读一次
    with open(os.path.join(ROOT, "app", "src", "main", "AndroidManifest.xml"), encoding="utf-8") as f:
        manifest = f.read()
    # RECORD_AUDIO 必须在清单里：录音是 App 自己做的（听写 API 靠它喂音频），没权限直接没声音。
    check("语音权限：RECORD_AUDIO 必须在清单里（App 自己录音喂听写 API）",
          "RECORD_AUDIO" in manifest,
          "manifest RECORD_AUDIO missing")
    check("ProbeActivity 不随包发货（临时调试入口，发版前删除）",
          "ProbeActivity" not in manifest,
          "probe activity shipped")
    check("语音：退出时释放 TTS 与识别器",
          "voice?.shutdown()" in ma and "mic?.destroy()" in ma,
          "missing voice cleanup")

    # ---- 语音输入：走讯飞听写（系统识别服务这台 vivo 根本没有；网关也拒音频）----
    cf = src("Config.kt")
    check("语音输入：凭据在 Config，连接走 wss 鉴权 URL，凭据缺失时给键盘话筒的兜底",
          "IAT_APP_ID" in cf and "IAT_API_KEY" in cf and "IAT_API_SECRET" in cf
          and "Iat.authUrl" in vi and "explainNoVoice" in ma,
          "missing IAT config wiring")
    check("语音输入：麦克风权限运行时申请（授权后接着听，拒绝给去设置的路）",
          "RECORD_AUDIO" in ma and "requestPermissions" in ma and "REQ_MIC" in ma
          and "onRequestPermissionsResult" in ma and "micGranted" in ma,
          "missing runtime mic permission")
    check("语音输入：兜底路（弹键盘用输入法话筒）仍在",
          "explainNoVoice" in ma and "focusInput" in ma and "打开键盘" in ma
          and "fun focusInput" in cu and "showSoftInput" in cu,
          "missing no-service fallback")
    check("语音输入：系统识别路径已整体退场（RecognizerIntent/REQ_RECOG 不许回流）",
          not os.path.exists(os.path.join(ROOT, "app", "src", "main", "java", "cn", "wbphone", "agent", "VoiceRec.kt"))
          and "ACTION_RECOGNIZE_SPEECH" not in ma and "REQ_RECOG" not in ma
          and "input_audio" not in ma,
          "system recognition remnants found")
    check("语音听写回调线程安全：网络线程的回调必须 runOnUiThread 包回主线程",
          "runOnUiThread" in vi and "userStop" in vi and "running" in vi,
          "iat callbacks not ui-safe")

    # ---- impeccable 轻审计的修法（防回退）----
    check("触控目标：输入行三键 ≥44dp，待发图删除键是 30dp 视觉 + 44dp 热区",
          'LinearLayout.LayoutParams(dp(44), dp(44))' in cu
          and "FrameLayout.LayoutParams(dp(30), dp(30), Gravity.CENTER)" in cu,
          "touch targets regressed")
    check("无障碍：发送键有 contentDescription（读屏用户点 ↑ 得知道是发送）",
          'contentDescription = "发送"' in cu,
          "missing send label")
    check("文案：语音输入失败提示给可执行的下一条路（键盘话筒 / 授权路径），不甩锅用户",
          "键盘话筒" in ma and "权限" in ma and "runOnUiThread" in vi,
          "mic copy regressed")

    # ---- 轮数放开 + 卡死检测 ----
    al = src("AgentLoop.kt")
    cf = src("Config.kt")
    pt = src("PhoneTools.kt")
    so = src("ScreenOutline.kt")
    pa = src("PhoneAccessibilityService.kt")
    check("轮数上限 24→48，到上限自动替用户说「继续」最多续 2 次（不再硬停晾任务）",
          "MAX_TURNS = 48" in cf and "MAX_CONTINUES = 2" in cf
          and "continue@outer" in al and "budget += maxTurns" in al,
          "missing auto-continue")
    check("卡死检测：连续相同操作先提醒（给滚动留台阶）再止损",
          "STALL_REPEAT_ROUNDS" in cf and "nudged" in al
          and 'put("content", STALL_NUDGE)' in al,
          "missing repeat stall")
    check("卡死检测：连续屏幕动作失败按调用累计止损（读屏成功不清零，治「每轮换序号」绕过）",
          "STALL_FAIL_CALLS = 6" in cf and "mutatingFails" in al
          and "if (anyOk)" not in al and "failedRounds" not in al,
          "missing fail stall")
    check("失败的动作不清「界面没动」计数（只有成功的动作才证明界面动了）",
          "mutatingFails = 0" in al and "mutatingFails += 1" in al
          and "只有**成功**的动作才有资格证明" in al,
          "failed action resets ineffective counter")
    check("微信三步文案唯一一份拷贝（三个注入点全引用 WECHAT_PASTE_STEPS）",
          "const val WECHAT_PASTE_STEPS" in src("PhoneTools.kt")
          and src("PhoneTools.kt").count("WECHAT_PASTE_STEPS") >= 3
          and "WECHAT_PASTE_STEPS" in so
          and "仅有的两份" not in so,
          "wechat steps duplicated")
    check("压缩摘要带「不通的路」（失败工具按 路：现象 记账，多级压缩继承）",
          "deadEnds" in al and "callRoads" in al and '"- 堵："' in al,
          "missing dead-end brief")
    # 真机事故：问答压几轮后答案磨没了、问题躺在摘要里被当待办，模型把已答的全重答一遍
    check("压缩问答账本：纯提问与回答成对入「问」（判定+配对+继承三条腿都要在）",
          '"- 问："' in al and "looksLikeQuestion" in al and "MAX_BRIEF_QA" in al
          and '→ 答：' in al and "不要重新作答" in al and "只对照还没完成的部分" in al,
          "qa ledger missing")
    check("摘要旧话术已废弃（「完成后逐条对照」会把已答问题框成待办）",
          "完成后逐条对照" not in al and "「问」都已回答过" in src("PhonePrompt.kt"),
          "old closing line remains")
    check("压缩阈值 96K（2026-12-08 由 48K 翻倍：长任务里 4.8 万压得太勤，一次压缩 = 一整轮摘要调用 + 一次挪切点的风险，间隔翻倍省下的调用比多留的几万字便宜）",
          "const val COMPACT_AT_CHARS = 96_000" in al,
          "compact threshold not raised")
    check("模型摘要只写叙事：账本共用 collectLedgers，过程行逐条 `· ` 前缀可继承",
          "collectLedgers" in al and "summarizeWithModel" in al and "SUMMARY_PROMPT" in al
          and 'body.append("· ").append(s)' in al and "PROGRESS_HEAD" in al
          and "summarizeWithModel(0, tailStart) ?: brief(0, tailStart)" in al,
          "model summary path missing")
    check("摘要调用用小 maxTokens，且与采样降级/粘住回落互不污染",
          "const val SUMMARY_MAX_TOKENS = 2_500" in al
          and "maxTokens = SUMMARY_MAX_TOKENS" in al
          and "maxTokens: Int? = null" in src("CloudClient.kt")
          and "minOf(maxTokens, Config.MAX_TOKENS_FALLBACK)" in src("CloudClient.kt"),
          "summary maxTokens wrong")
    check("识图 800 字按图类型放宽（文档/题目/表格 1500）",
          "界面/照片类总长不超过 800 字" in al and "1500 字" in al,
          "missing img-note widen")

    # == 定时任务（2026-11-21 设计 · 落地版）==
    mf = io.open(os.path.join(ROOT, "app", "src", "main", "AndroidManifest.xml"), encoding="utf-8").read()
    check("定时任务权限：USE_EXACT_ALARM（普通级声明即授予；SCHEDULE_EXACT_ALARM 在 Android 14 对新装默认拒绝，别用）",
          "USE_EXACT_ALARM" in mf and "WAKE_LOCK" in mf and "USE_FULL_SCREEN_INTENT" in mf
          and 'android.permission.SCHEDULE_EXACT_ALARM"' not in mf,
          "alarm permissions wrong")
    check("定时任务组件注册：叫醒铃 + 执行服务 + 亮屏页",
          'android:name=".AlarmReceiver"' in mf and 'android:name=".SchedulerService"' in mf
          and 'android:name=".WakeActivity"' in mf,
          "missing components")
    check("执行前检查清单：无障碍/登录/租约任一不过就跳过并留痕，绝不静默丢",
          "TaskScheduler.afterRun" in src("SchedulerService.kt")
          and "PhoneLease.tryAcquire" in src("SchedulerService.kt")
          and "A11yKeeper.granted" in src("SchedulerService.kt")
          and "RunStatus.SKIPPED" in src("SchedulerService.kt"),
          "missing pre-run checks")
    check("任务 Store 原子写：临时文件 + rename（会话文件非原子覆盖的老毛病不带进新表）",
          "renameTo" in src("ScheduledTaskStore.kt") and ".tmp" in src("ScheduledTaskStore.kt"),
          "store not atomic")
    check("无人值守授权档在闸门侧实现：全权自动放行 / 只读直接拒，默认档超时拉长",
          "autoApproveBlocked" in src("Approval.kt") and "autoDenyBlocked" in src("Approval.kt")
          and "SCHEDULED_READ_ONLY" in src("Approval.kt")
          and "applyScheduledPolicy" in src("AgentHost.kt") and "askScheduled" in src("AgentHost.kt"),
          "missing auth tiers")
    check("开机重建闹钟；到点广播只做轻活（任务在前台服务里跑）",
          "TaskScheduler.scheduleAll" in src("BootReceiver.kt")
          and "startForegroundService" in src("AlarmReceiver.kt"),
          "missing boot rebuild")
    ss2 = src("SchedulerService.kt")
    check("drain 等任务收尾（CountDownLatch）：前台身份撑满全程、执行窗口真串行；"
          "收摊用 stopSelfResult(锁内读到的最新 startId)——冻住旧 id 会让服务永远停不下来",
          "CountDownLatch" in ss2 and "latch.await" in ss2
          and "stopSelfResult(" in ss2 and "lastStartId" in ss2 and "stopSelf()" not in ss2,
          "premature stopSelf")
    check("drain 线程每任务独立兜底：store 异常不能杀死调度线程（draining 永久 true 是 N2）",
          "catch (e: Throwable)" in ss2 and "调度兜底" in ss2
          and "val task = try {" in ss2,
          "drain thread unprotected")
    ah = src("AgentHost.kt")
    sched_zone = ah[ah.index("fun askScheduled"):]
    check("done 回调包 try/finally：落记录抛错不能连锁跳过放租约（N3）",
          "定时任务收尾回调出错" in sched_zone
          and sched_zone.index("PhoneLease.release(rt.id)")
          > sched_zone.index("定时任务收尾回调出错"),
          "done callback unguarded")
    check("askScheduled 两处提前 return 也放租约：worker 没启动就没有 finally，"
          "调用方已 handedOff 跳过清理，漏放就是卡到进程重启的死租约",
          sched_zone.count("PhoneLease.release(sessionId)") >= 2,
          "lease leak on early return")
    check("虚拟屏路由：聊天虚拟屏会话（background: 前缀）用后台工具箱，前台不动",
          "if (id.startsWith(BG_PREFIX)) backgroundToolbox() else toolbox!!" in ah,
          "bg toolbox unrouted")
    ssb = src("SchedulerService.kt")
    check("定时任务不进虚拟屏后台分支（2026-11-23 裁定不变：锁屏压制绕不开，"
          "后台虚拟屏只留给聊天点名）——无后台分支、无夜间模式、无掩护层",
          "runInBackground" not in ssb and "NightCover" not in ssb
          and "screen_brightness" not in ssb
          and "PhoneLease.tryAcquire(leaseId)" in ssb,
          "scheduled must be fg-only")
    check("定时任务 WakeLock 分型：锁屏后台用 PARTIAL（只保 CPU），前台用 SCREEN_BRIGHT + "
          "ACQUIRE_CAUSES_WAKEUP（要亮着的屏才接得住手势）；拿反了等于半夜主动亮屏",
          "PowerManager.PARTIAL_WAKE_LOCK" in ssb
          and "PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP" in ssb
          and ssb.index("PowerManager.PARTIAL_WAKE_LOCK")
          < ssb.index("PowerManager.SCREEN_BRIGHT_WAKE_LOCK"),
          "wake lock type mixed up")
    check("锁屏判定收进纯函数（SchedulePolicy.lockDecision / backgroundMode），"
          "调度侧只按结论行事——三处口径（WakeLock、工具拦截、提示词）必须同源",
          "SchedulePolicy.lockDecision(" in ssb and "SchedulePolicy.backgroundMode(" in ssb
          and "fun lockDecision(" in src("ScheduledTask.kt")
          and "fun backgroundMode(" in src("ScheduledTask.kt")
          and "when (task.lockPolicy)" not in ssb,
          "lock decision still inline")
    check("锁屏后台模式下「先停下」降级为只读：审批卡没人看得见，挂满 2 小时会把串行队列堵死；"
          "真走到审批也不点亮屏幕",
          "background && task.authTier == AuthTier.PAUSE_BEFORE_SIDE_EFFECT" in ssb
          and "AuthTier.READ_ONLY" in ssb
          and "if (!background) wakeScreen" in ssb,
          "no tier downgrade")
    check("锁屏后台模式口径传给 askScheduled（WakeLock 这么说、工具层就得这么做）",
          "askScheduled(leaseId, task.prompt, lockedMode = background)" in ssb,
          "lockedMode not propagated")
    ptb = src("PhoneTools.kt")
    check("锁屏后台模式硬拦一切 phone_*：锁屏上按坐标会点到紧急拨号/相机/关闭闹钟，"
          "提示词劝阻挡不住这种错",
          "fun setLockedMode(" in ptb and "SCREEN_LOCKED" in ptb
          and 'name.startsWith("phone_") && screenBlocked(owner)' in ptb,
          "screen tools not blocked when locked")
    check("锁屏拦截是「按会话登记 + 每次调用复查」，不是全局开关：另一个会话正在聊天时"
          "不能被一起锁死，用户中途解锁要立刻放开",
          "private val lockedOwners" in ptb and "d.screenLocked()" in ptb
          and "lockedOwners.remove(owner)" in ptb,
          "locked mode leaks across sessions")
    check("DeviceApi 新增 screenLocked() 有默认实现（假设备不必改，加方法前的行为不变）",
          "fun screenLocked(): Boolean = false" in src("DeviceApi.kt")
          and "override fun screenLocked()" in src("PhoneAccessibilityService.kt"),
          "screenLocked missing")
    ahl = src("AgentLoop.kt")
    check("锁屏后台模式提示词走尾部注入（不进 system，保前缀缓存），并明确要求写「需要解锁才能做」",
          "LOCKED_HEADER" in ahl and "LOCKED_NOTE" in ahl
          and "需要解锁手机才能做" in ahl
          and "lockedNote = if (lockedMode) LOCKED_NOTE else" in ahl,
          "locked note missing")
    mab = src("MainActivity.kt")
    check("编辑页锁屏档三档循环（等解锁 → 未锁才跑 → 锁屏也跑）+ 当场解释文案",
          "LockPolicy.RUN_LOCKED -> LockPolicy.WAIT_UNLOCK" in mab
          and "锁屏也跑（只做后台）" in mab and "fun lockHint(" in mab,
          "lock policy ui not three-way")
    # ---- 模型自己建定时任务（schedule_task）----
    check("schedule_task 工具：宿主接了实现端才暴露；分发在租约/闸门之前（它不碰屏幕）",
          "if (scheduleCtl != null) base.put(ScheduleTool.SCHEMA)" in ptb
          and 'if (name == ScheduleTool.NAME)' in ptb
          and ptb.index('if (name == ScheduleTool.NAME)') < ptb.index("if (!ensureLease(owner))"),
          "schedule tool not wired")
    sch = src("ScheduleTool.kt")
    check("定时任务工具：解析与措辞是纯 JVM（不 import android），"
          "认不出的时间/日期一律报错——猜错时间的代价是半夜三点响",
          "import android" not in sch and "fun plan(" in sch
          and "return Plan.Bad(\"time 要写成 HH:mm" in sch
          and "?: return null" in sch,
          "schedule parser not pure")
    check("定时任务工具实现在 AgentHost：create 走 plan + TaskScheduler.save（重排闹钟），"
          "enable/disable 也走 save 而不是 upsert（否则「启用了但不跑」）",
          "private fun scheduleCtl(" in ah and "TaskScheduler.save(appContext, p.task)" in ah
          and "TaskScheduler.save(appContext, updated)" in ah
          and "TaskScheduler.delete(appContext, f.task.id)" in ah,
          "schedule ctl missing")
    check("定时任务自己在跑时不许再建任务（会成倍复制，且永不停止）",
          "SCHEDULE_IN_TASK" in ah and "owner.startsWith(SCHEDULED_ID_PREFIX)" in ah,
          "schedule recursion unguarded")
    check("新建前查重走纯函数 duplicateOf（模型重发一次不许滚出第二条同时辰任务），"
          "且只比启用的（停用的旧版不该挡）",
          "fun duplicateOf(" in sch and "it.enabled &&" in sch
          and "ScheduleTool.duplicateOf(store.all(), p.task)" in ah
          and '"DUPLICATE"' in ah,
          "schedule duplicate guard missing")
    check("全权档不许从对话里建（被注入的网页只要能让模型说「以后不用问我」就拿到长期通行证），"
          "schema 的 tier 里也不再给 full 这个选项",
          '"NEED_USER_CONFIRM"' in ah and '"enum": ["readonly", "pause"]' in sch
          and '"full"' not in sch.split('"tier"')[1][:140],
          "full tier creatable from chat")
    check("schedule_task 的 schema 把「什么时候该建」写成判据（不写这句模型会答「请去设置页加」），"
          "并给全 action/prompt/repeat/time/days/date/lock_policy/tier",
          '"name": "schedule_task"' in sch and "不要让用户自己去设置页加" in sch
          and all(k in sch for k in
                  ['"action"', '"prompt"', '"repeat"', '"time"', '"days"', '"date"',
                   '"lock_policy"', '"tier"']),
          "schedule schema incomplete")
    check("提示词写明这个能力：用户说「每天 8 点…」直接建好，别让用户去设置页",
          "用 schedule_task 直接建好并开启" in src("PhonePrompt.kt")
          and "不要让用户自己去设置页加" in src("PhonePrompt.kt"),
          "prompt lacks schedule capability")
    check("子代理仍只能读：白名单工具箱只包 Workbench，schedule_task 不会漏进去",
          "val all = bench.schemas()" in src("SubAgent.kt")
          and "ScheduleTool" not in src("SubAgent.kt"),
          "subagent can schedule")
    check("ScheduledTask 数据模型无 runInBackground 字段（编辑页开关一并删除）",
          "runInBackground" not in src("ScheduledTask.kt"),
          "task model still has bg flag")
    check("Shizuku 三态与命令执行（am start --display / input -d 的唯一通道）",
          "pingBinder" in src("ShizukuClient.kt") and "IShizukuService" in src("ShizukuClient.kt")
          and "newProcess" in src("ShizukuClient.kt"),
          "shizuku client incomplete")
    check("虚拟屏三铁律：OWN_CONTENT_ONLY 标志 + ImageReader surface + 常驻排空线程",
          "VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY" in src("BackgroundDisplay.kt")
          and "ImageReader" in src("BackgroundDisplay.kt")
          and "acquireLatestImage" in src("BackgroundDisplay.kt"),
          "virtual display rules violated")
    check("虚拟屏设备层禁纯金融类应用（微信/QQ 放行：看红点）+ 禁系统 Intent",
          "isFinanceOnlyApp" in src("BackgroundDevice.kt") and "PAYMENT_APP_BLOCKED" in src("BackgroundDevice.kt")
          and "MESSENGER_WITH_WALLET" in src("Approval.kt") and "UNSUPPORTED" in src("BackgroundDevice.kt"),
          "bg payment guard missing")
    check("建屏后推帧点亮（亮屏时给 SF 内容好上电；熄屏点不亮是系统行为，操作不依赖它）",
          "lockHardwareCanvas" in src("BackgroundDisplay.kt")
          and "unlockCanvasAndPost" in src("BackgroundDisplay.kt")
          and "postFrame()" in src("BackgroundDisplay.kt"),
          "virtual display wake missing")
    check("前台虚拟屏开关：工具只在宿主接了实现端才暴露，规则写死「只有用户明确点名才用」",
          "if (virtualCtl != null) base.put(VIRTUAL_SCHEMA)" in src("PhoneTools.kt")
          and "只在用户明确说出「虚拟屏」或「不打扰模式」时才调用" in src("PhoneTools.kt")
          and "phone_virtual_screen" in src("PhonePrompt.kt"),
          "virtual screen switch missing")
    check("虚拟屏会话：设备层按会话分路 + 租约走后台槽（与物理屏互不阻塞）",
          "owner in virtualSessions" in src("AgentHost.kt")
          and "if (onVirtual) PhoneLease.tryAcquireBackground(owner) else PhoneLease.tryAcquire(owner)" in src("PhoneTools.kt")
          and "deviceProvider: (owner: String) -> DeviceApi?" in src("PhoneTools.kt"),
          "virtual routing missing")
    check("进入虚拟屏过环境三道闸（Shizuku 连接/授权/无障碍），退出不拆屏（拆了设置页跳「未启动」）",
          "SHIZUKU_NOT_RUNNING" in ah and "SHIZUKU_NOT_AUTHORIZED" in ah
          and "NO_ACCESSIBILITY" in ah
          and ah.count("BackgroundDisplay.destroy()") == 0,
          "virtual env gates missing")
    check("序号表按屏分两份：前台物理屏与后台虚拟屏各一份状态，tap 按当前屏的表取坐标",
          "class ScreenState" in src("PhoneTools.kt")
          and "fgState" in src("PhoneTools.kt") and "bgState" in src("PhoneTools.kt")
          and "screenStateFor" in src("PhoneTools.kt")
          and "screenState().outline" in src("PhoneTools.kt"),
          "shared outline table")
    check("Shizuku binder 死了拆虚拟屏（注入与后台启动全断，空壳屏不留）",
          "addBinderDeadListener" in src("ShizukuClient.kt")
          and "BackgroundDisplay.destroy()" in src("MainActivity.kt"),
          "binder death leaks display")
    check("建屏互斥：ensure/create 共用一把锁，重建前放掉旧屏",
          "createLock" in src("BackgroundDisplay.kt")
          and "synchronized(createLock)" in src("BackgroundDisplay.kt")
          and "getAndSet(null)" in src("BackgroundDisplay.kt"),
          "display create race")
    check("虚拟屏 singleTask 页被系统路由回主屏时先自愈（带显示参数重新拉起，页面状态保留），拉不回才报错",
          "packageOnDisplay" in src("PhoneAccessibilityService.kt")
          and "ROUTED_TO_MAIN_SCREEN" in src("BackgroundDevice.kt")
          and "recoverRouted" in src("BackgroundDevice.kt")
          and "lastSeenPkg" in src("BackgroundDevice.kt")
          and '"am", "start", "--display"' in src("BackgroundDevice.kt"),
          "routed-away not reported")
    check("跳屏自愈门条件不要求虚拟屏还亮着：内容被拖走后空屏会被系统熄掉\n"
          "（真机 2026-11-23 16:16：usable()=false 漏判，模型对黑屏连读三次没等来自愈），\n"
          "屏灭时改看物理屏是否交互（PowerManager.isInteractive）；拉起后重试读屏而非读一次定成败",
          "isInteractive" in src("BackgroundDevice.kt")
          and "PowerManager" in src("BackgroundDevice.kt")
          and "attempt < 4" in src("BackgroundDevice.kt"),
          "recovery gate still requires display ON")
    check("跳屏真实签名是 nodes==0 不是 windows==0：task 被拖走后虚拟屏残留系统/IME 窗口\n"
          "（真机 2026-11-23 00:34：windows>0 但 0 节点，windows==0 闸门整轮漏判）；\n"
          "工具描述不再写「不要点搜索」类规避规则——用户点名要搜索就照做，黑屏自愈兜底",
          "nodes == 0 && lastSeenPkg.isNotEmpty()" in src("BackgroundDevice.kt")
          and "nodes = r.optInt(\"nodes\", -1)" in src("BackgroundDevice.kt")
          and "不要点搜索" not in src("PhoneTools.kt")
          and "黑屏时月溯会自动把应用拉回虚拟屏" in src("PhoneTools.kt"),
          "jump signature still window-count based")
    check("虚拟屏进入顺序写死：phone_status 只管物理屏会话，用户点名虚拟屏直接 on\n"
          "（真机 2026-11-23 19:06：免费模型一半次数在纠结「先 status 还是先 on」，空转数轮）",
          "不要先调 phone_status" in src("PhoneTools.kt")
          and "直接 phone_virtual_screen" in src("PhoneTools.kt"),
          "status-then-virtual ambiguity still present")
    check("截图归属写死：图片消息在对话里用户直接可见，点开可放大/存相册\n"
          "（真机 2026-11-23 19:06：模型纠结「虚拟屏用户看不到，怎么交付截图」空转数轮；\n"
          "19:39 用户反馈：图能看到但点不开也存不了）",
          "你和用户都能直接看到" in src("PhoneTools.kt")
          and "全屏放大" in src("PhoneTools.kt")
          and "setOnClickListener { ImageViewer.open(act, bitmap) }" in src("ChatUi.kt")
          and "MediaStore.Images.Media.RELATIVE_PATH" in src("ImageViewer.kt")
          and "Pictures" in src("ImageViewer.kt"),
          "screenshot delivery / viewer missing")
    check("用户发的图实时渲染：submit 不再提前清 pendingImages（原来清早了，\n"
          "实时气泡只剩占位句，图要退出会话重进才出现）；占位句从气泡挪进模型 payload\n"
          "（气泡 display 只在发文件时挂占位，纯图不写字）；点缩略图优先解码 dataUrl 原图全屏",
          "openFull(shown[0], photoUrls.getOrNull(0))" in src("ChatUi.kt")
          and "photoUrls: List<String> = emptyList()" in src("ChatUi.kt")
          and 'val display = text.ifEmpty { fileNote ?: "" }' in src("ChatUi.kt")
          and "modelNote" in src("ChatUi.kt")
          and "photoUrls = images ?: emptyList()" in src("MainActivity.kt")
          and 'it.optJSONArray("photos") != null' in src("MainActivity.kt"),
          "user photo not rendered live")
    check("卡死检测内容感知：同样的调用但结果变了=推进（刷 feed 不误停），同调用同结果才算打转",
          "lastDigest" in src("AgentLoop.kt") and "turnDigest" in src("AgentLoop.kt")
          and "sig == lastSig && digest == lastDigest" in src("AgentLoop.kt"),
          "stall detector not content-aware")
    check("设置页写明版本限制：Android 11 以下直接说清，不让用户反复点自检",
          "Build.VERSION.SDK_INT < 30" in src("MainActivity.kt")
          and "需要 Android 11+" in src("MainActivity.kt"),
          "version gate missing")
    check("暗态可用：操作只判屏在不在，不判电源状态（熄屏时系统把虚拟屏标 OFF，窗口树还在）",
          "!BackgroundDisplay.isAlive()" in src("BackgroundDevice.kt")
          and "!BackgroundDisplay.usable()" in src("BackgroundDevice.kt")
          and "暗态" in src("BackgroundDevice.kt")
          and "if (isAlive())" in src("BackgroundDisplay.kt"),
          "dark state gating wrong")
    check("Store.history 与 appendHistory 同一把全局锁（读写撞上不丢 runCount）",
          "fun history(id: String): List<Triple<Long, RunStatus, String>> = synchronized(LOCK)"
          in src("ScheduledTaskStore.kt"),
          "history unlocked")
    ts = src("TaskScheduler.kt")
    check("任务库变更通知 UI 重画（跑完还停在「还没跑过」是真机抓出来的第一版毛病）",
          "onChanged" in ts and "notifyChanged()" in ts
          and "scheduledRefresher" in src("MainActivity.kt"),
          "missing change hook")
    check("ONCE 跑成功就整体删除（结果已在完成通知里，别留死卡）；跳过/失败保留",
          "ScheduleKind.ONCE && status == RunStatus.OK" in ts
          and "store.delete(task.id)" in ts,
          "missing once auto-delete")
    check("删除任务连运行记录一起清（UI 文案承诺「运行记录清空」）",
          "historyFile(id).delete()" in src("ScheduledTaskStore.kt"),
          "delete leaves history orphan")
    ss = src("SchedulerService.kt")
    check("定时执行串行化：队列 + 单 drain（闸门全进程一份，重叠换档互相打回）",
          "runQueue" in ss and "draining" in ss and "executeSafely" in ss,
          "missing serialization")
    check("意外异常不静默吞：FAILED 落记录 + 通知 + finally 清现场（租约/策略/WakeLock）",
          "执行出错" in ss and "RunStatus.FAILED" in ss and "handedOff" in ss
          and "} finally {" in ss and "restoreApprovalPolicy" in ss,
          "missing failure cleanup")
    check("交接成功的路径不再动闸门/租约（同步 finally 会把无人值守档提前还原）",
          "if (!handedOff) {" in ss,
          "cleanup races the handoff")
    check("审批挂起超时 2 小时（12 小时会把交互任务 PHONE_BUSY 挡一宿）",
          "timeoutSeconds = 2 * 3600" in src("AgentHost.kt")
          and "12 * 3600" not in src("AgentHost.kt"),
          "approval timeout too long")
    ah = src("AgentHost.kt")
    sched_body = ah[ah.index("fun askScheduled"):]
    check("先还策略、后放租约（倒过来留「租约已空、闸门还是无人值守档」窗口）",
          sched_body.index("done(ok, summary)") < sched_body.index("PhoneLease.release(rt.id)"),
          "restore/lease order wrong")
    check("afterRun 防 -1 循环：nextRun<=0 一律视为没有下一次（WEEKLY 空 days 会排出立即触发的闹钟）",
          "takeIf { it > 0 }" in src("TaskScheduler.kt"),
          "missing -1 guard")
    check("Store 锁是全局的（闹钟铃/服务/UI/开机各自 new 实例，实例锁拦不住跨实例交错）",
          "companion object" in src("ScheduledTaskStore.kt") and "private val LOCK" in src("ScheduledTaskStore.kt")
          and "synchronized(lock)" not in src("ScheduledTaskStore.kt"),
          "store lock is per-instance")
    check("SKIP_AND_CATCH_UP 死档已删（无此锁屏档、任务无 catchUp 字段；补跑是运行时机，在 MissedRun）",
          "SKIP_AND_CATCH_UP" not in src("ScheduledTask.kt") and "val catchUp" not in src("ScheduledTask.kt"),
          "dead lock policy remains")
    sc2 = src("ScheduledTask.kt")
    check("错过补跑：判定是纯函数（宽限期防跟正常到点抢跑；禁用/未排程不算错过）",
          "object MissedRun" in sc2 and "fun overdue(" in sc2 and "GRACE_MS" in sc2,
          "missing missed-run pure logic")
    check("错过补跑：入口在 TaskScheduler，三个触发点都接上（开 app / 开机 / 闹钟投递）",
          "fun catchUpMissed(" in ts and "runCatchUp" in ts
          and "catchUpMissed" in src("MainActivity.kt")
          and "catchUpMissed" in src("BootReceiver.kt")
          and "catchUpMissed" in src("AlarmReceiver.kt"),
          "catch-up hooks missing")
    check("补跑防双跑：队列条目带来源，catchup/alarm 执行前各自复核到点时刻",
          "MODE_CATCHUP" in ss and "MODE_ALARM" in ss and "EXTRA_MODE" in ss
          and "补跑取消" in ss and "已被重新安排过，跳过" in ss,
          "catch-up double-run guard missing")
    # v1.7.36-38 连环翻车（外审清单 B1/B2）：广播里重排会把过期态抹掉，执行口复核把
    # 该跑的全静默跳过。修法=职责分离：AlarmReceiver 只补跑不重排；scheduleAll 只归
    # BootReceiver 且必须跳过过期任务（过期的归补跑，跑完 afterRun 自己排下一轮）。
    br, ar = src("BootReceiver.kt"), src("AlarmReceiver.kt")
    check("补跑职责分离：AlarmReceiver 不做重排（重排会让准点闹钟被复核跳过）",
          "TaskScheduler.scheduleAll" not in ar and "TaskScheduler.catchUpMissed" in ar
          and br.index("TaskScheduler.catchUpMissed") < br.index("TaskScheduler.scheduleAll"),
          "alarm receiver must not reschedule")
    check("scheduleAll 跳过过期任务（过期现场归补跑，重排会把补跑复核杀掉）",
          "MissedRun.overdue" in ts and "补跑的现场" in ts,
          "scheduleAll missing overdue guard")
    wbk2, ss2 = src("Workbench.kt"), src("SchedulerService.kt")
    check("补跑触发点：冷启动和热启动（onNewIntent）都要接（singleTop 下 onCreate 不重跑）",
          src("MainActivity.kt").count("catchUpMissedAsync") >= 2
          and "fun catchUpMissedAsync" in src("MainActivity.kt"),
          "catch-up missing hot-start hook")
    check("执行等待上限单一口径：WakeLock 租期与 latch 等待同源（锁先过期任务卡死半路）",
          ss2.count("EXEC_WAIT_SECONDS") >= 2 and "30 * 60 * 1000L" not in ss2,
          "wakelock/latch window mismatch")
    check("LOCKED_BOOT_COMPLETED 已摘（无 directBootAware 系统不发，纯摆设）",
          "LOCKED_BOOT_COMPLETED" not in br and "LOCKED_BOOT_COMPLETED" not in mf,
          "locked-boot filter remains")
    check("MCP 每服务停用真正生效：清工具表 + 三个出口都按 mcpAllowed 把关",
          "mcpTools.clear()" in wbk2
          and wbk2.count("mcpAllowed(pair.first.serverName)") >= 2
          and "已被用户停用" in wbk2,
          "mcp per-server disable is cosmetic")
    mc = src("McpClient.kt")
    check("MCP 工具白名单：配置能读 tools、连接时只注册点名的（聚合服务上百工具不能全塞）",
          "val tools: List<String> = emptyList()" in mc
          and 'optJSONArray("tools")' in mc
          and "res.tools.filter { it.name in s.tools }" in wbk2
          and "白名单里有" in wbk2,
          "mcp tools allowlist missing")
    ma = src("MainActivity.kt")
    check("MCP 工具白名单能在设置页勾选：读清单走后台线程、勾选即写回 mcp.json 并触发重连",
          "选工具 ›" in ma and "fun showMcpTools(" in ma and "fun saveMcpTools(" in ma
          and "mcpToolCache" in ma and "runOnUiThread" in ma
          and "一个都不勾 = 不过滤" in ma
          and "fun refreshMcpRegistration()" in src("AgentHost.kt"),
          "mcp tool picker UI missing")
    check("全权委托在编辑页可选：选档弹一次确认、保存再弹一次（双确认，防误触危险档）",
          ma.count("全权委托确认") >= 2 and "tierBeforeFull" in ma
          and "二期再放开" not in ma,
          "full delegate not selectable")
    check("无效操作检测：动作前后大纲一致时给 screen_changed:false + 改道提示",
          "screenState().beforeAction" in pt and "screen_changed" in pt and "warning" in pt,
          "missing unchanged signal")
    check("零变化警告不再推荐「换序号点击」（WebView 页上正是这条在打转）",
          "换用 phone_tap 的序号点击" not in pt and "phone_tap_at" in pt,
          "warning text regressed")
    check("答题页零变化降级为中性 note（大纲恒定，warning 会把模型逼疯）",
          "quizPage" in pt and "答题页大纲恒定" in pt,
          "missing quiz-page note")
    check("学习通大纲带答题页工序卡（按包名挂，不带学术诚信字眼）",
          "com.chaoxing" in so and "〔学习通答题页〕" in so
          and "不必反复权衡" in so and "学术诚信" not in so,
          "missing chaoxing hint")
    check("WebView 窗口的坐标点按跳过 ACTION_CLICK 直接走真手势（学习通点不住的根因）",
          "hasWebView" in pa and "webViewWindow" in pa and "GestureDescription" in pa,
          "missing webview gesture routing")
    check("卡死检测口径三：连续几轮「有动作但界面零变化」先提醒再止损",
          "STALL_INEFFECTIVE_ROUNDS = 3" in cf and "ineffectiveRounds" in al
          and "STALL_INEFFECTIVE_NUDGE" in al,
          "missing ineffective stall")
    check("点按手势 100ms（60ms 会被部分 WebView 当误触丢掉）",
          "moveTo(x.toFloat(), y.toFloat()) }, 100" in pa,
          "tap too fast")
    # 真实故障：微信搜索框对 ACTION_SET_TEXT 返回 true 却一个字都没进去，
    # 工具照报成功 → 模型以为输好了、截图还空着 → 在「点一下→输入→截图」里死循环。
    check("输入必回读验证：performAction 返回 true 不算成功，界面里看到字才算",
          "writeAndVerify" in pa and "stableLanded" in pa and "landed(text)" in pa
          and "ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE" in pa,
          "input not verified after write")
    check("输入三次机会：直接写 → 等页面稳下来点一次再写 → 剪贴板粘贴",
          "pasteViaClipboard" in pa and "SETTLE_WAIT_MS" in pa and "FOCUS_WAIT_MS" in pa,
          "missing input fallback chain")
    check("输入失败要显式报错并给出下一步（不许静默返回成功）",
          "INPUT_NOT_TAKEN" in pa and "不要再重复同样的动作" in pa
          and 'optString("code", "INPUT_FAILED")' in pt,
          "input failure not surfaced")
    check("剪贴板粘贴前先清空（半截旧字会拼成「小小罗」）",
          "focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, clear)" in pa,
          "paste may duplicate existing text")

    print("\n== 服务端侧断言 ==")
    check("假服务器收到 6 次 A 请求（多轮 tool calling）", counters["A"] == 6, counters)
    check("B 场景共 2 次请求（401 后重试一次）", counters["B"] == 2, counters)

    # PB：两个带预览图的工具调用 → 图消息必须排在全部 tool 消息之后。
    # 插在 tool 流中间会被服务端 400（code 11148，2026-11-25 真机实录）。
    pb_reqs = requests_by_scenario.get("PB", [])
    if pb_reqs:
        msgs = pb_reqs[-1]["messages"]
        ai = next(i for i, m in enumerate(msgs)
                  if m.get("role") == "assistant" and m.get("tool_calls"))
        pair_ids = [c["id"] for c in msgs[ai]["tool_calls"]]
        # 两条 tool 必须连续紧随 tool_calls；带 image_url 的 user 消息要在
        # 它们之后（省 token 规则会把较早的图降级成占位文本，只留最后一张）
        after = msgs[ai + 1:ai + 3]
        img_idx = next((i for i, m in enumerate(msgs) if i > ai + 1
                        and isinstance(m.get("content"), list)
                        and any(isinstance(p, dict) and p.get("type") == "image_url"
                                for p in m["content"])), -1)
        check("预览图不插进 tool 结果流中间（连续两次带图调用也合法，HTTP 400 修复）",
              [m.get("role") for m in after] == ["tool", "tool"]
              and [m.get("tool_call_id") for m in after] == pair_ids
              and img_idx > ai + 2
              and all(m.get("role") != "assistant" for m in msgs[ai + 1:img_idx]),
              "roles=%s" % [m.get("role") for m in msgs[ai:ai + 5]])

    a_reqs = requests_by_scenario.get("A", [])
    if a_reqs:
        head = a_reqs[0]
        check("请求体显式带 temperature=0.2", head.get("temperature") == 0.2, head.get("temperature"))
        check("请求体显式带 top_p=0.9", head.get("top_p") == 0.9, head.get("top_p"))
        check("请求体显式带 max_tokens=16384", head.get("max_tokens") == 16384, head.get("max_tokens"))

        hinted = []
        for req in a_reqs:
            for m in req.get("messages", []):
                if m.get("role") == "tool" and "_next" in str(m.get("content")):
                    hinted.append(str(m.get("content")))
        check("动作类工具的结果里挂了核对提示", len(hinted) >= 2, len(hinted))
        check("核对提示进了历史（说明是给模型的，不是只给界面）",
              any("screen_after" in h for h in hinted), (hinted[0][:120] if hinted else ""))

        # 读屏类工具不该挂提示——白烧上下文
        all_tools = [str(m.get("content")) for m in a_reqs[-1].get("messages", []) if m.get("role") == "tool"]
        check("读屏结果没被塞核对提示",
              not any("elements" in t and "_next" in t for t in all_tools),
              "tools=%d" % len(all_tools))

    def count_images(req):
        n = 0
        for m in req.get("messages", []):
            c = m.get("content")
            if isinstance(c, list):
                for p in c:
                    if isinstance(p, dict) and p.get("type") == "image_url":
                        n += 1
        return n

    def dropped_notes(req):
        return sum(
            1 for m in req.get("messages", [])
            if isinstance(m.get("content"), str) and "已省略" in m["content"]
        )

    e_reqs = requests_by_scenario.get("E", [])
    check("E 场景共 3 次请求（截图两次后收敛）", len(e_reqs) == 3, len(e_reqs))
    if len(e_reqs) >= 3:
        check("截图之前请求里没有图片", count_images(e_reqs[0]) == 0, count_images(e_reqs[0]))
        check("第一次截图后请求里带 1 张图", count_images(e_reqs[1]) == 1, count_images(e_reqs[1]))
        check("第二次截图后仍只有 1 张图（旧的已降级）",
              count_images(e_reqs[2]) == 1, count_images(e_reqs[2]))
        check("旧图位置留下占位文本，消息结构不变",
              dropped_notes(e_reqs[2]) == 1, dropped_notes(e_reqs[2]))

        url = None
        for m in e_reqs[1].get("messages", []):
            c = m.get("content")
            if isinstance(c, list):
                for p in c:
                    if isinstance(p, dict) and p.get("type") == "image_url":
                        url = (p.get("image_url") or {}).get("url")
        check("图片以 data URL 形式发送且为 jpeg",
              bool(url) and url.startswith("data:image/jpeg;base64,"), str(url)[:40])

        tool_body = "".join(
            str(m.get("content")) for m in e_reqs[1].get("messages", []) if m.get("role") == "tool"
        )
        check("tool 消息里没有混入 base64（否则模型看不见还白烧 token）",
              "base64" not in tool_body, tool_body[:80])

    b_tokens = [a.split()[-1] for s, a in auth_headers if s == "B"]
    check("401 后带的是刷新后的新令牌", len(b_tokens) == 2 and b_tokens[0] != b_tokens[1], b_tokens)

    check("web_fetch 真的发出了 HTTP 请求", "/page" in get_paths, get_paths)
    check("shell 解释器探测结果已记录", True, sh_path or "none")

    k_reqs = requests_by_scenario.get("K", [])
    check("采样参数被拒后自动重试一次", len(k_reqs) == 2, len(k_reqs))
    if len(k_reqs) == 2:
        check("首次请求确实带了 temperature", k_reqs[0].get("temperature") == 0.2, k_reqs[0].get("temperature"))
        check("重试时三个采样参数全部摘掉",
              all(key not in k_reqs[1] for key in ("temperature", "top_p", "max_tokens")),
              sorted(k_reqs[1].keys()))

    # 思考深度：请求体带 reasoning_effort，被拒只摘它一个，采样参数要留着
    q_reqs = requests_by_scenario.get("Q", [])
    check("思考深度被拒后自动回落重试（共 2 次请求）", len(q_reqs) == 2, len(q_reqs))
    if len(q_reqs) == 2:
        check("首次请求确实带了 reasoning_effort=low",
              q_reqs[0].get("reasoning_effort") == "low", q_reqs[0].get("reasoning_effort"))
        check("回落请求不再带 reasoning_effort",
              "reasoning_effort" not in q_reqs[1], sorted(q_reqs[1].keys()))
        check("回落时采样参数仍在（两个开关互不牵连）",
              q_reqs[1].get("temperature") == 0.2, q_reqs[1].get("temperature"))
    r_reqs = requests_by_scenario.get("R", [])
    check("高档位发出 reasoning_effort=high",
          bool(r_reqs) and r_reqs[0].get("reasoning_effort") == "high",
          r_reqs[0].get("reasoning_effort") if r_reqs else "没有请求")
    # 标准档必须和旧版逐字节一致：多一个字段就等于把老用户的缓存前缀作废。
    if a_reqs:
        check("标准档请求体里没有 reasoning_effort（与旧版一致）",
              all("reasoning_effort" not in r for r in a_reqs),
              [sorted(r.keys()) for r in a_reqs[:1]])

    # 模型切换：两轮请求的 model 字段必须不同，且第二轮仍带着同一段历史
    i_reqs = requests_by_scenario.get("I", [])
    check("I 场景共 2 次请求", len(i_reqs) == 2, len(i_reqs))
    if len(i_reqs) == 2:
        check("I 第一次用的是 hy3", i_reqs[0].get("model") == "hy3", i_reqs[0].get("model"))
        check("I 第二次换成了 glm-5.3", i_reqs[1].get("model") == "glm-5.3", i_reqs[1].get("model"))
        check("I 换模型后历史仍然带着", len(i_reqs[1].get("messages") or []) == 1,
              len(i_reqs[1].get("messages") or []))

    check("F 场景共 3 次请求（读屏 → 被拦 → 收尾）", counters["F"] == 3, counters["F"])
    check("G 场景共 4 次请求（第三次被拒后中止，没再问模型）", counters["G"] == 4, counters["G"])
    check("H 场景共 3 次请求（第一个任务 2 次 + 恢复后 1 次）", counters["H"] == 3, counters["H"])

    # H：恢复历史后的第二个任务，请求里必须带着上次的上下文，且不含任何图片
    # CO：上下文真超窗口时，第二次请求必须是**砍过**的，不是原样再发一遍。
    co_reqs = requests_by_scenario.get("CO", [])
    if len(co_reqs) >= CO_ROUNDS + 2:
        co_rejected = co_reqs[CO_ROUNDS].get("messages") or []
        co_retried = co_reqs[-1].get("messages") or []
        check("上下文溢出：重发的是砍过的历史，不是原样再发一遍",
              len(co_rejected) > len(co_retried),
              "CO message counts: %s" % [len(r.get("messages") or []) for r in co_reqs])
        check("上下文溢出：重发后仍然保留首条指令（不把任务本身砍掉）",
              co_retried and co_retried[0].get("role") == "system"
              and any("随便答点什么" in json.dumps(m, ensure_ascii=False) for m in co_retried),
              json.dumps(co_retried, ensure_ascii=False)[:300])
    else:
        check("上下文溢出：重发的是砍过的历史，不是原样再发一遍",
              False, "CO 请求数 %d" % len(co_reqs))

    # L0：占位只发生在发出去的副本上——请求体里老结果变短，本体原文还在（harness 已验）。
    l0_reqs = requests_by_scenario.get("L0", [])
    if l0_reqs:
        l0_msgs = l0_reqs[0].get("messages") or []
        l0_tools = [m for m in l0_msgs if m.get("role") == "tool"]
        l0_omitted = [m for m in l0_tools if "_omitted" in str(m.get("content"))]
        check("L0：老工具结果在发出去的请求里被占位", len(l0_omitted) >= 2,
              "omitted=%d / tool=%d" % (len(l0_omitted), len(l0_tools)))
        check("L0：最新几条工具结果保留全文（模型正在用它们）",
              len(l0_tools) - len(l0_omitted) >= 1,
              "kept=%d" % (len(l0_tools) - len(l0_omitted)))
        check("L0：占位后单条体积大幅下降",
              all(len(str(m.get("content"))) < 3000 for m in l0_omitted),
              [len(str(m.get("content"))) for m in l0_omitted])
    else:
        check("L0：老工具结果在发出去的请求里被占位", False, "L0 请求数 %d" % len(l0_reqs))

    h_reqs = requests_by_scenario.get("H", [])
    if len(h_reqs) >= 3:
        h_msgs = h_reqs[2].get("messages", [])
        h_texts = [m.get("content") for m in h_msgs if isinstance(m.get("content"), str)]
        check("恢复历史后，新请求里带着上次的任务原文", "打开设置" in h_texts, h_texts[:3])
        check("恢复历史后，新请求里没有任何图片（落盘前剥掉了）",
              all("image_url" not in json.dumps(m, ensure_ascii=False) for m in h_msgs))
        check("恢复历史后，system 消息仍然在最前",
              bool(h_msgs) and h_msgs[0].get("role") == "system")
    else:
        check("恢复历史后，新请求里带着上次的任务原文", False, "H 请求数 %d" % len(h_reqs))

    # N：记忆/技能注入——不进 system（保前缀稳定），附在最后一条 user 消息上，且每轮现取
    n_reqs = requests_by_scenario.get("N", [])
    check("N 场景共 2 次请求（两次独立任务）", len(n_reqs) == 2, len(n_reqs))
    if len(n_reqs) == 2:
        def sys_text(req):
            for m in req.get("messages") or []:
                if m.get("role") == "system":
                    return m.get("content") or ""
            return ""

        def last_user_text(req):
            c = ""
            for m in req.get("messages") or []:
                if m.get("role") == "user":
                    c = m.get("content") if isinstance(m.get("content"), str) else json.dumps(m.get("content"), ensure_ascii=False)
            return c

        n0, n1 = n_reqs[0], n_reqs[1]
        s0, s1 = sys_text(n0), sys_text(n1)
        check("system 保持纯净：不拼记忆也不拼技能索引",
              "weekly-report" not in s0 and "用户叫罗唯珍" not in s0, s0[-150:])
        check("system 只有一条（网关对 role=system 敏感，不添乱）",
              sum(1 for m in n0.get("messages") or [] if m.get("role") == "system") == 1, "")
        tail0 = last_user_text(n0)
        check("技能索引附在最后一条 user 消息上",
              "weekly-report" in tail0 and "不是本轮指令" in tail0, tail0[-160:])
        check("索引仍排在长期记忆之前（顺序与旧版一致）",
              "用户叫罗唯珍" in tail0 and tail0.find("weekly-report") < tail0.find("用户叫罗唯珍"),
              "%d vs %d" % (tail0.find("weekly-report"), tail0.find("用户叫罗唯珍")))
        check("附带的背景资料有明确分隔头（模型不会当成用户指令）",
              "不是本轮指令" in tail0, tail0[-120:])
        # 每轮现取：源清空后，整个请求里（不只 system）都不该再有它
        check("索引每轮现取：源清空后第二次请求里不再有它",
              "weekly-report" not in json.dumps(n1, ensure_ascii=False), s1[-150:])
        # 时间注入：模型没有时钟，不喂就只会截图翻状态栏
        m_time = re.search(r"【当前时间（取自手机系统时钟）】(\d{4}-\d{2}-\d{2} 周. \d{2}:\d{2})", tail0)
        check("N 请求尾部附带当前时间（模型没有时钟，必须喂）",
              bool(m_time), tail0[-140:])
        if m_time:
            check("附带的时间取自真实系统时钟（日期与测试机当天一致）",
                  m_time.group(1).startswith(time.strftime("%Y-%m-%d")), m_time.group(1))
        check("时间不进 system（前缀缓存不受影响）",
              "手机系统时钟）】" not in s0, "")
        # 前缀稳定的核心证据：两轮请求的 system 逐字节相同
        check("两轮请求的 system 逐字节一致（上下文缓存可命中）", s0 == s1, "")

    # TN：人情味开关。语气段走 extras 通道，关掉整段消失。
    if requests_by_scenario.get("TN"):
        tn0, tn1 = requests_by_scenario["TN"][0], requests_by_scenario["TN"][1]
        s_tn0 = sys_text(tn0)
        tail_tn0 = last_user_text(tn0)
        check("语气段附在末条 user 消息上（不进 system 正文）",
              "先接住情绪" in tail_tn0 and "先接住情绪" not in s_tn0, tail_tn0[-160:])
        check("语气段有明确分隔头（行为指令，不是可参考可不参考的资料）",
              "语气指令" in tail_tn0 and "不是背景资料" in tail_tn0, tail_tn0[-140:])
        check("语气段排在背景资料之后（离回答最近，注意力最足）",
              tail_tn0.find("语气指令") > tail_tn0.find("当前时间"), "")
        check("开关关掉后语气段整段消失（不是留占位）",
              "先接住情绪" not in json.dumps(tn1.get("messages", []), ensure_ascii=False), "")

    # A：无记忆无技能的普通任务——除历史追加外前缀必须纹丝不动
    if a_reqs:
        sys_set = {json.dumps(r.get("messages", [])[0], ensure_ascii=False, sort_keys=True)
                   for r in a_reqs if r.get("messages")}
        check("A 场景所有轮次的 system 逐字节一致", len(sys_set) == 1, len(sys_set))
        check("A 场景没有任何背景资料注入（extras 为空就什么都不附）",
              all("不是本轮指令" not in json.dumps(r.get("messages", []), ensure_ascii=False) for r in a_reqs), "")
        check("A 场景（无记忆无技能）也附带当前时间",
              all("当前时间" in json.dumps(r.get("messages", []), ensure_ascii=False) for r in a_reqs), "")

    # X：思考落盘的边界——留在历史里给用户看，但绝不发给上游
    x_reqs = requests_by_scenario.get("X", [])
    if x_reqs:
        all_msgs = [m for r in x_reqs for m in (r.get("messages") or [])]
        check("思考全文只留给用户：任何一次请求的 messages 里都没有 _think",
              all("_think" not in m for m in all_msgs),
              [sorted(m.keys()) for m in all_msgs][:3])
        # 剥字段不能顺手把工具调用/结果弄丢：第二轮还带着那条 assistant+tool 配对
        second = x_reqs[1].get("messages") or [] if len(x_reqs) > 1 else []
        check("剥掉 _think 后工具调用与结果仍然配对完整",
              any(m.get("role") == "assistant" and m.get("tool_calls") for m in second)
              and any(m.get("role") == "tool" for m in second),
              [m.get("role") for m in second])
        # 重启后那轮请求：历史整段还带着（说明 _think 不影响落盘/恢复）
        check("恢复历史后的请求里历史仍然完整（还带着之前的对话）",
              len(x_reqs) >= 3 and any(
                  m.get("role") == "assistant" and (m.get("content") or "") == "屏幕上是一个设置页。"
                  for m in (x_reqs[2].get("messages") or [])),
              "%d 次请求" % len(x_reqs))
        # 思考回传：第二条请求把上一轮工具调用的思考截断版挂回 reasoning_content（只回这一条）
        if len(x_reqs) >= 2:
            r2 = x_reqs[1].get("messages") or []
            echoes = [m for m in r2 if m.get("role") == "assistant" and m.get("reasoning_content")]
            check("思考回传：带工具调用的上一轮思考截断版挂在 reasoning_content 上",
                  len(echoes) == 1 and echoes[0].get("reasoning_content").startswith("先读屏看看")
                  and echoes[0].get("tool_calls"),
                  [sorted(m.keys()) for m in echoes][:2])
        else:
            check("思考回传：X 场景至少两轮请求", False, "%d 次请求" % len(x_reqs))

    # EC：思考回传被上游 400 拒掉 → 摘掉重发并粘住，之后一个 reasoning_content 都不能再有
    ec_reqs = requests_by_scenario.get("EC", [])
    if ec_reqs:
        check("思考回传被拒：第一次 400 的请求里确实带了 reasoning_content（先试再退）",
              len(ec_reqs) >= 2 and any(
                  m.get("role") == "assistant" and m.get("reasoning_content")
                  for m in (ec_reqs[1].get("messages") or [])),
              "%d 次请求" % len(ec_reqs))
        check("思考回传被拒：重发及之后的请求全部摘干净（粘住）",
              all(all("reasoning_content" not in m for m in (r.get("messages") or []))
                  for r in ec_reqs[2:]),
              "%d 次请求" % len(ec_reqs))

    # TL：截断的工具调用绝不能执行。第二轮请求的尾部必须是 nudge（user），
    # 一个 role=tool 的结果消息都不能有——执行了的话工具结果会以 tool 消息出现。
    tl_reqs = requests_by_scenario.get("TL", [])
    if tl_reqs:
        msgs2 = tl_reqs[1].get("messages") or [] if len(tl_reqs) > 1 else []
        check("撞上限带工具调用：截断调用未入历史未执行（第二轮尾部是 nudge）",
              any(m.get("role") == "user" and "接着写" in (m.get("content") or "")
                  for m in msgs2[-2:])
              and not any(m.get("role") == "tool" for m in msgs2),
              [m.get("role") for m in msgs2])
    else:
        check("撞上限带工具调用：TL 场景至少跑了两轮", False, "no requests")

    # MT：O1 回落行为——第一次 16384 被拒，之后全部 8192（粘住）
    mt_reqs = requests_by_scenario.get("MT", [])
    if mt_reqs:
        toks = [(r.get("max_tokens") or 0) for r in mt_reqs]
        check("max_tokens 回落：第一次 16384 被拒后全部 8192（粘住）",
              len(toks) >= 2 and toks[0] == 16384 and all(t == 8192 for t in toks[1:]),
              toks)
    else:
        check("max_tokens 回落：MT 场景至少跑了两轮", False, "no requests")

    # harness 断言名直接从源码提取。手工维护的 expected 列表从 1.7.5x 就没同步过——
    # 审查清单实锤：1146 个 result 只有 348 个被 runner 校验，其余失败是静默的。
    # 自动提取保证「harness 里跑了的都算数」，新加断言零维护。
    harness_src = open(os.path.join(ROOT, "tools", "jvmtest", "AgentHarness.kt"), encoding="utf-8").read()
    expected = sorted(set(re.findall(r'result\(\s*"([a-z0-9_]+)"', harness_src)))
    # harness_crash 是 main 的 catch 兜底（只在崩溃时输出），常规运行不存在，不算缺断言
    expected = [n for n in expected if n != "harness_crash"]
    check("harness 断言提取非空", len(expected) > 500, len(expected))
    for name in expected:
        ok, detail = results.get(name, (False, "断言没有执行"))
        check(name, ok, detail)

    shutil.rmtree(work, ignore_errors=True)

    print("\n通过 %d 项，失败 %d 项" % (len(passed), len(failed)))
    if failed:
        for f in failed:
            print("  - " + f)
        sys.exit(1)
    print("agent loop 验证全部通过")


if __name__ == "__main__":
    main()
