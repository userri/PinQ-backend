#!/usr/bin/env python3
"""기능 확인 — `measure.py <mode> --func --keep` 으로 띄운 spike-app 에 대해 돈다.

1. JWT · Redis : 회원가입 → Redis 에 refresh token 저장 → /api/auth/refresh (Redis GET·DEL·SET, jjwt 서명) → 그 토큰으로 인증 API
2. 타임존     : 앱이 방금 쓴 users.created_at 과 KST 현재 시각의 차, 앱 로그 시각의 오프셋
3. Anthropic  : 시드 퀴즈 하나를 /api/admin/quizzes/{id}/verify — 스텁이 valid=false 를 돌려준다. 파싱이 실패하면 fail-open 으로 true 가 나온다
4. 네이버 · jsoup · OpenAI : /api/admin/quizzes/test-generate (실제 API, .env 키)
5. FCM · 스케줄러 : 알림 시각을 다음 30분 슬롯으로, 디바이스 토큰 등록. 1분 뒤(NOTIFICATION_CRON 매분) `func.py --after-slot` 로 로그 · 스텁 기록 확인
"""
import datetime as dt, json, re, subprocess, sys, time
sys.path.insert(0, __import__("os").path.dirname(__file__))
from measure import req, login, sh

KST = dt.timezone(dt.timedelta(hours=9))


def mysql(q):
    return sh(f"docker exec spike-mysql mysql -uspike -pspike-pass pinq_spike -N -e \"{q}\" 2>/dev/null").strip()


def main():
    if "--after-slot" in sys.argv:
        log = sh("docker logs spike-app 2>&1")
        for pat in [r"\[알림\].*", r"FCM.*", r"Firebase.*"]:
            for m in re.findall(pat, log)[-6:]:
                print("APP ", m[:200])
        print(sh("docker logs spike-stub 2>&1 | grep -E 'oauth2|fcm' | tail -5"))
        return

    out = {}
    uid, token = login()
    t, code, _ = req("/api/users/me/stats", token)
    out["1_jwt_redis"] = {"user_id": uid, "refresh->access": "ok", "auth_api_status": code}

    created = mysql(f"SELECT created_at FROM users WHERE id={uid}")
    now_kst = dt.datetime.now(KST).replace(tzinfo=None)
    diff = (now_kst - dt.datetime.fromisoformat(created.split(".")[0])).total_seconds() if created else None
    offs = re.findall(r"^\d{4}-\d\d-\d\dT[\d:.]+([+-]\d\d:\d\d|Z)", sh("docker logs spike-app 2>&1"), re.M)
    out["2_timezone"] = {"users.created_at": created, "kst_now": now_kst.isoformat(timespec="seconds"),
                         "diff_s": diff, "log_offset": offs[:1]}

    qid = mysql("SELECT id FROM quiz ORDER BY id LIMIT 1")
    _, code, p = req(f"/api/admin/quizzes/{qid}/verify", token, "POST", {})
    out["3_anthropic_stub_verify"] = {"status": code, "body": json.loads(p)}

    t0 = time.time()
    try:
        _, code, p = req("/api/admin/quizzes/test-generate?category=STOCK", token, "POST", {}, timeout=300)
        body = json.loads(p)
        out["4_naver_jsoup_openai"] = {"status": code, "secs": round(time.time() - t0, 1), "success": body.get("success"),
                                       "tried": body.get("candidatesTried"),
                                       "quiz": (body.get("quiz") or {}).get("question"),
                                       "article": (body.get("quiz") or {}).get("articleTitle"),
                                       "raw_keys": list(body.keys())}
    except Exception as e:
        out["4_naver_jsoup_openai"] = {"error": repr(e)}

    now = dt.datetime.now(KST)
    # 스케줄러는 현재 시각을 30분 단위로 내림한 슬롯을 처리한다 → 현재 슬롯으로 넣으면 다음 매분 실행에서 보낸다
    slot = now.replace(minute=now.minute - now.minute % 30).strftime("%H:%M")
    _, c1, _ = req("/api/users/me/notification-settings", token, "PUT", {"enabled": True, "time": slot})
    _, c2, _ = req("/api/users/me/device-tokens", token, "POST", {"token": "spike-device-token-0001"})
    out["5_fcm_setup"] = {"slot": slot, "settings": c1, "device_token": c2,
                          "today_quiz_count": mysql("SELECT COUNT(*) FROM quiz WHERE quiz_date=CURDATE()")}
    print(json.dumps(out, ensure_ascii=False, indent=1))


if __name__ == "__main__":
    main()
