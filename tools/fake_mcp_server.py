#!/usr/bin/env python3
"""假 MCP 服务（Streamable HTTP）：真机端到端测试用。

和 tools/jvmtest/AgentHarness.kt 的 scenarioMcp 同一套行为，但跑在真 HTTP 端口上，
给手机上的月溯连。用法：

    python tools/fake_mcp_server.py [端口]        # 默认 9000，监听 0.0.0.0

提供三个工具：
    echo  —— 原样回传 arguments（验证参数传递 + 成功路径）
    boom  —— 永远 isError（验证「调用通了但工具报错」的透传）
    slow  —— 睡 5 秒再回（验证手机端 60s 调用超时内能等住）

每次响应都带 MCP-Session-Id，服务端打印每条请求的 method（不打印 headers，
和月溯客户端「headers 永不入日志」的约定对称）。
"""
import json
import sys
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

SESSION_ID = "fake-sess-1"
NEXT_ID = [0]


def rpc_ok(req_id, result):
    return json.dumps({"jsonrpc": "2.0", "id": req_id, "result": result}).encode("utf-8")


def rpc_err(req_id, message):
    return json.dumps(
        {"jsonrpc": "2.0", "id": req_id, "error": {"code": -32601, "message": message}}
    ).encode("utf-8")


class Handler(BaseHTTPRequestHandler):
    def log_message(self, fmt, *args):  # 默认日志太啰嗦，换成自己的
        pass

    def do_POST(self):
        length = int(self.headers.get("Content-Length", 0))
        try:
            body = json.loads(self.rfile.read(length).decode("utf-8"))
        except Exception:
            self.send_response(400)
            self.end_headers()
            return

        # 有 id 的是请求；没有的是通知（notifications/initialized），不用回
        req_id = body.get("id")
        method = body.get("method", "")
        params = body.get("params") or {}
        sid_in = self.headers.get("MCP-Session-Id", "-")
        print("[%s] %s (session: %s)" % (time.strftime("%H:%M:%S"), method, sid_in), flush=True)

        if method == "initialize":
            resp = rpc_ok(req_id, {
                "protocolVersion": "2025-06-18",
                "serverInfo": {"name": "fake-pc", "version": "1.0"},
                "capabilities": {},
            })
        elif method == "tools/list":
            schema_obj = {"type": "object", "properties": {}}
            resp = rpc_ok(req_id, {"tools": [
                {"name": "echo", "description": "原样回传 arguments，用来验证链路",
                 "inputSchema": {"type": "object",
                                 "properties": {"q": {"type": "string"}},
                                 "required": ["q"]}},
                {"name": "boom", "description": "永远报错的工具（测试 isError 透传）",
                 "inputSchema": schema_obj},
                {"name": "slow", "description": "睡 5 秒再回（测试超时内能等住）",
                 "inputSchema": schema_obj},
            ]})
        elif method == "tools/call":
            name = params.get("name", "")
            args = params.get("arguments") or {}
            if name == "slow":
                time.sleep(5)
                text = "slow done (等了 5 秒)"
                is_err = False
            elif name == "boom":
                text = "工具内部炸了"
                is_err = True
            else:  # echo
                text = "echo:" + json.dumps(args, ensure_ascii=False)
                is_err = False
            resp = rpc_ok(req_id, {
                "content": [{"type": "text", "text": text}],
                "isError": is_err,
            })
        elif req_id is None:
            self.send_response(202)  # 通知：无响应体
            self.send_header("MCP-Session-Id", SESSION_ID)
            self.end_headers()
            return
        else:
            resp = rpc_err(req_id, "no such method: %s" % method)

        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("MCP-Session-Id", SESSION_ID)
        self.send_header("Content-Length", str(len(resp)))
        self.end_headers()
        self.wfile.write(resp)


def main():
    port = int(sys.argv[1]) if len(sys.argv) > 1 else 9000
    srv = ThreadingHTTPServer(("0.0.0.0", port), Handler)
    print("假 MCP 服务已启动：http://0.0.0.0:%d/mcp  (Ctrl+C 停止)" % port, flush=True)
    srv.serve_forever()


if __name__ == "__main__":
    main()
