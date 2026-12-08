#!/usr/bin/env python3
"""외부 API HTTPS 스텁 — 네트워크 별칭으로 api.anthropic.com · oauth2.googleapis.com · fcm.googleapis.com 을 대신 받는다.

앱의 실제 코드 경로(HTTP 클라이언트 · TLS · 응답 JSON 파싱)를 네이티브에서 돌려 보기 위한 것이고, 받은 요청을 한 줄씩 stdout 에 남긴다.
응답 본문은 각 API 문서의 응답 형식을 따라 손으로 만든 샘플이다(실제 응답을 캡처한 것이 아니다).
"""
import json, ssl
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

ANTHROPIC = {
    "id": "msg_stub01", "type": "message", "role": "assistant", "model": "claude-opus-4-8",
    "content": [{"type": "text", "text": "```json\n{\"valid\": false, \"reason\": \"stub: 오답 2 도 기사 기준으로 참이다\"}\n```"}],
    "stop_reason": "end_turn", "stop_sequence": None,
    "usage": {"input_tokens": 1234, "output_tokens": 56, "cache_creation_input_tokens": 0, "cache_read_input_tokens": 1000},
}


class H(BaseHTTPRequestHandler):
    def do_POST(self):
        n = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(n).decode("utf-8", "replace")
        host = self.headers.get("Host", "")
        print(f"STUB {host} {self.path} len={n} body={body[:300]!r}", flush=True)
        if self.path.startswith("/v1/messages"):
            out = ANTHROPIC
        elif self.path.startswith("/token"):
            out = {"access_token": "ya29.stub", "expires_in": 3599, "token_type": "Bearer"}
        elif ":send" in self.path:
            project = self.path.split("/")[3]
            out = {"name": f"projects/{project}/messages/0:stub"}
        else:
            self.send_response(404); self.end_headers(); return
        data = json.dumps(out, ensure_ascii=False).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json; charset=UTF-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def log_message(self, *a):
        pass


ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
ctx.load_cert_chain("/certs/server.crt", "/certs/server.key")
srv = ThreadingHTTPServer(("0.0.0.0", 443), H)
srv.socket = ctx.wrap_socket(srv.socket, server_side=True)
print("stub listening :443", flush=True)
srv.serve_forever()
