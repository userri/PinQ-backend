#!/usr/bin/env python3
"""JVM · 네이티브 앱을 같은 방법으로 기동하고 잰다.

사용:
  python3 spike/native/measure.py jvm     [--ddl update] [--runs 3] [--no-load]
  python3 spike/native/measure.py native  [--runs 3] [--tz-mode arg|tool|none] [--xmx 320m]

측정:
  - 컨테이너 시작(docker run 반환 직전) → /actuator/health 200 까지 벽시계 시간
  - 앱 로그의 "Started ... in N seconds (process running for M)"
  - 기동 직후 · 부하 뒤 /proc/1/status 의 VmRSS(현재) · VmHWM(최대)
  - 부하: 엔드포인트마다 첫 요청 1회 시간 + N 회(동시 4) p50 · p95
환경: compose.yml 의 spike-mysql · spike-redis 가 떠 있어야 한다. 앱 컨테이너는 --cpus 2 (운영 B2ats_v2 = 2 vCPU).
"""
import argparse, json, os, re, statistics, subprocess, sys, time, urllib.request, uuid
from concurrent.futures import ThreadPoolExecutor

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(HERE, "out")
PORT = 18080
BASE = f"http://localhost:{PORT}"
JWT_SECRET = "spike-only-0123456789abcdef0123456789abcdef0123456789abcdef"  # 스파이크 전용 더미
ADMIN_SECRET = "spike-admin"

COMMON_ENV = {
    "SPRING_PROFILES_ACTIVE": "prod",
    "DB_HOST": "spike-mysql", "DB_PORT": "3306", "DB_NAME": "pinq_spike",
    "DB_USERNAME": "spike", "DB_PASSWORD": "spike-pass",
    "REDIS_HOST": "spike-redis",
    "JWT_SECRET": JWT_SECRET, "ADMIN_SECRET": ADMIN_SECRET,
    "TZ": "Asia/Seoul",
}

READ_ENDPOINTS = [
    "/api/app/config",
    "/api/quizzes/today",
    "/api/reviews/today",
    "/api/reviews/garden",
    "/api/users/me/stats",
    "/api/users/me/grass",
    "/api/users/me/concept-stats",
    "/api/me/attempts",
    "/api/me/wrong-notes",
    "/api/bookmarks",
    "/api/users/me/notification-settings",
    "/api/admin/audit/counts",
]


def sh(cmd, check=True):
    return subprocess.run(cmd, shell=True, check=check, capture_output=True, text=True).stdout


def load_dotenv_keys():
    """메인 체크아웃 .env 에서 네이버 · OpenAI 키만 읽는다(DB 값은 읽지 않는다). 값은 출력하지 않는다."""
    keys = {}
    path = os.path.expanduser("~/SSAFY/PinQ-backend/.env")
    for line in open(path):
        k, _, v = line.strip().partition("=")
        if k in ("NAVER_CLIENT_ID", "NAVER_CLIENT_SECRET", "OPENAI_API_KEY"):
            keys[k] = v.strip().strip('"')
    return keys


def docker_run(mode, ddl, tz_mode, xmx, func):
    sh("docker rm -f spike-app", check=False)
    env = dict(COMMON_ENV, DDL_AUTO=ddl)
    jvm_props = [f"-Xmx{xmx}"]
    mounts = []
    if func:
        # 스텁 경유 기능 확인: Anthropic · Google OAuth · FCM 은 stub 컨테이너가, 네이버 · OpenAI 는 실제 API 가 받는다
        env.update(load_dotenv_keys())
        env["ANTHROPIC_API_KEY"] = "sk-ant-spike-dummy"
        env["NOTIFICATION_CRON"] = "0 * * * * *"  # 알림 스케줄러를 매분 0초에 — 30분 슬롯을 기다리지 않는다
        env["FIREBASE_SERVICE_ACCOUNT_BASE64"] = open(os.path.join(OUT, "stub/sa.b64")).read().strip()
        mounts.append(f"-v {OUT}/stub/truststore.jks:/app/truststore.jks:ro")
        jvm_props += ["-Djavax.net.ssl.trustStore=/app/truststore.jks", "-Djavax.net.ssl.trustStorePassword=changeit"]
    if mode == "jvm":
        env["JAVA_TOOL_OPTIONS"] = " ".join(["-Duser.timezone=Asia/Seoul"] + jvm_props)
        image = "eclipse-temurin:17-jre"
        mounts.append(f"-v {OUT}/app.jar:/app/app.jar:ro")
        cmd = "java -jar /app/app.jar"
    else:
        image = "pinq-spike-native"
        args = list(jvm_props)
        if tz_mode == "arg":
            args.append("-Duser.timezone=Asia/Seoul")
        if tz_mode == "tool":  # 운영 compose 처럼 JAVA_TOOL_OPTIONS 에만 건다 — 네이티브는 읽지 않는다
            env["JAVA_TOOL_OPTIONS"] = "-Duser.timezone=Asia/Seoul"
        cmd = " ".join(args)
    if tz_mode == "none":
        env.pop("TZ", None)
    envs = " ".join(f"-e {k}" for k in env)
    t0 = time.time()
    subprocess.run(f"docker run -d --name spike-app --cpus 2 --network pinq-spike -p {PORT}:8080 "
                   f"{' '.join(mounts)} {envs} {image} {cmd}", shell=True, check=True,
                   capture_output=True, env=dict(os.environ, **env))
    return t0


def wait_healthy(t0, timeout=180):
    while time.time() - t0 < timeout:
        try:
            with urllib.request.urlopen(BASE + "/actuator/health", timeout=1) as r:
                if r.status == 200:
                    return time.time() - t0
        except Exception:
            pass
        if sh("docker inspect -f '{{.State.Running}}' spike-app", check=False).strip() != "true":
            print(sh("docker logs spike-app 2>&1 | tail -60", check=False))
            raise SystemExit("app container exited")
        time.sleep(0.05)
    raise SystemExit("not healthy in time")


def mem():
    s = sh("docker exec spike-app cat /proc/1/status")
    get = lambda k: int(re.search(rf"{k}:\s+(\d+) kB", s).group(1)) // 1024
    # RssAnon: 힙 등 익명 메모리(내보내려면 스왑에 써야 함). RssFile: 실행 파일 · jar 매핑(깨끗하면 버리고 다시 읽을 수 있음)
    return {"VmRSS_MB": get("VmRSS"), "VmHWM_MB": get("VmHWM"), "RssAnon_MB": get("RssAnon"), "RssFile_MB": get("RssFile")}


def started_line():
    log = sh("docker logs spike-app 2>&1")
    m = re.search(r"Started \S+ in ([\d.]+) seconds \(process running for ([\d.]+)\)", log)
    return (float(m.group(1)), float(m.group(2))) if m else (None, None)


def req(path, token, method="GET", body=None, timeout=30):
    h = {"X-Admin-Secret": ADMIN_SECRET}
    if token:  # 잘못된 Bearer 는 JwtAuthFilter 가 401 로 막는다
        h["Authorization"] = f"Bearer {token}"
    data = None
    if body is not None:
        data = json.dumps(body).encode()
        h["Content-Type"] = "application/json"
    r = urllib.request.Request(BASE + path, data=data, headers=h, method=method)
    t = time.perf_counter()
    with urllib.request.urlopen(r, timeout=timeout) as resp:
        payload = resp.read()
        code = resp.status
    return time.perf_counter() - t, code, payload


def login():
    """사용자 행을 SQL 로 넣고(/api/users/register 는 인증 대상) → Redis 에 refresh token 직접 저장 →
    /api/auth/refresh 로 앱이 JWT 를 발급하게 한다(Redis 읽기·삭제·쓰기 + jjwt 서명)."""
    nick = "spike" + uuid.uuid4().hex[:6]
    uid = sh("docker exec spike-mysql mysql -uspike -pspike-pass pinq_spike -N -e \""
             "INSERT INTO users (created_at, updated_at, current_streak, graduated_review_count, max_streak, nickname,"
             f" notification_enabled) VALUES (NOW(6), NOW(6), 0, 0, 0, '{nick}', 0); SELECT LAST_INSERT_ID();\" 2>/dev/null").strip()
    rt = str(uuid.uuid4())
    sh(f"docker exec spike-redis redis-cli SET refresh:{rt} {uid} EX 600")
    _, code, p = req("/api/auth/refresh", None, "POST", {"refreshToken": rt})
    tok = json.loads(p)
    return uid, tok["accessToken"]


def answer_today(token):
    """오늘 문항을 모두 푼다 — 통계 · 잔디 · 복습 · 오답노트 API 가 빈 결과가 아니라 실제 행을 읽게 한다(쓰기 경로도 한 번 지난다)."""
    _, _, p = req("/api/quizzes/today", token)
    out = []
    for i, q in enumerate(json.loads(p)):
        choice = q["choices"][i % 2]["id"]  # 절반은 정답(보기 1), 절반은 오답
        _, code, _ = req(f"/api/quizzes/{q['id']}/answer", token, "POST", {"choiceId": choice, "elapsedMs": 5000})
        out.append(code)
    return out


def load(token, n):
    answer_today(token)
    res = {}
    for ep in READ_ENDPOINTS:
        first, code, _ = req(ep, token)
        assert code == 200, (ep, code)
        with ThreadPoolExecutor(4) as ex:
            lat = sorted(ex.map(lambda _: req(ep, token)[0], range(n)))
        res[ep] = {
            "first_ms": round(first * 1000, 1),
            "p50_ms": round(statistics.median(lat) * 1000, 1),
            "p95_ms": round(lat[int(len(lat) * 0.95) - 1] * 1000, 1),
        }
    return res


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("mode", choices=["jvm", "native"])
    ap.add_argument("--ddl", default="validate")
    ap.add_argument("--runs", type=int, default=1)
    ap.add_argument("--n", type=int, default=200)
    ap.add_argument("--xmx", default="320m")
    ap.add_argument("--tz-mode", default="arg", choices=["arg", "tool", "none"])
    ap.add_argument("--no-load", action="store_true")
    ap.add_argument("--func", action="store_true", help="스텁 · 실제 키로 기능 확인용 기동")
    ap.add_argument("--keep", action="store_true", help="측정 뒤 컨테이너를 남긴다(기능 확인용)")
    a = ap.parse_args()

    results = []
    for i in range(a.runs):
        t0 = docker_run(a.mode, a.ddl, a.tz_mode, a.xmx, a.func)
        healthy = wait_healthy(t0)
        started, proc = started_line()
        time.sleep(2)
        r = {"run": i + 1, "healthy_s": round(healthy, 2), "started_in_s": started, "process_running_s": proc,
             "mem_after_start": mem()}
        if not a.no_load and i == a.runs - 1:
            uid, token = login()
            r["user_id"] = uid
            r["load"] = load(token, a.n)
            r["mem_after_load"] = mem()
            r["token"] = token
        results.append(r)
        print(json.dumps({k: v for k, v in r.items() if k != "token"}, ensure_ascii=False), flush=True)
        if i < a.runs - 1 or not a.keep:
            sh("docker rm -f spike-app", check=False)
    with open(os.path.join(OUT, f"measure-{a.mode}.json"), "w") as f:
        json.dump(results, f, ensure_ascii=False, indent=1)


if __name__ == "__main__":
    main()
