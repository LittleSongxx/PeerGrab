# -*- coding: utf-8 -*-
"""Deterministic mock backend + static server for PeerGrab UI acceptance tests.

The mock mirrors the shape of the real `Result{code,message,data}` API closely
enough to exercise the frontend (auth, errands, actions, wallet, credit,
notifications) without a database. It intentionally keeps a small state machine
so tests can assert real transitions (grab -> confirm -> pickup -> deliver ->
settle / cancel / dispute -> arbitrate).

Screenshots and UI smoke tests share this module so the demo data is identical.
"""

from __future__ import annotations

import json
import threading
import uuid
from functools import partial
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urlparse

BASE_TIME = "2026-10-19T09:30:00+08:00"

DEMO_PASSWORDS = {
    1001: "demo1001",
    2001: "demo2001",
    2002: "demo2002",
    9001: "demo9001",
    9002: "demo9002",
}

# v2 抢单的稳定业务码文案：与后端 ErrorCode 对齐，仅供 mock 响应使用。
GRAB_MESSAGES = {
    "INVALID_ARGUMENT": "请求参数无效",
    "ERRAND_NOT_FOUND": "任务不存在",
    "ROLE_NOT_ALLOWED": "当前角色不能参与抢单",
    "SELF_GRAB_FORBIDDEN": "不能抢自己发布的任务",
    "ALREADY_GRABBED": "你已抢过该任务",
    "SLOT_FULL": "名额已满",
    "ERRAND_NOT_GRABBABLE": "任务当前不可抢",
    "STALE_VERSION": "任务数据已被并发修改",
    "GRAB_CONFLICT": "并发冲突，抢单失败",
    "GRAB_RATE_LIMITED": "当前任务过热，请稍后再试",
    "DEPENDENCY_UNAVAILABLE": "依赖服务暂不可用，请稍后重试",
    "REQUEST_PROCESSING": "抢单请求处理中",
    "REQUEST_CONFLICT": "请求键与已有请求内容不匹配",
    "REQUEST_NOT_FOUND": "抢单请求不存在",
    "REQUEST_EXPIRED": "抢单请求已过期",
}

DEFAULT_VIEWPORT = {"width": 1440, "height": 900}
MOBILE_VIEWPORT = {"width": 390, "height": 844}

# Keep the WebSocket layer out of UI tests: the app must work when WS is absent.
WS_STUB = """
(() => {
  class MockWebSocket {
    static CONNECTING = 0;
    static OPEN = 1;
    static CLOSING = 2;
    static CLOSED = 3;
    constructor() { this.readyState = MockWebSocket.CLOSED; }
    close() {}
    send() {}
  }
  Object.defineProperty(window, "WebSocket", { value: MockWebSocket, configurable: true });
})();
"""

WS_BROKEN = """
(() => {
  function Broken() { throw new Error("websocket blocked by test"); }
  Object.defineProperty(window, "WebSocket", { value: Broken, configurable: true });
})();
"""


def ok(data=None):
    return 200, {"code": "OK", "message": "OK", "data": data}


def fail(code, message=None, data=None):
    return 200, {"code": code, "message": message or code, "data": data}


class MockState:
    def __init__(self):
        self.seq = 0
        self.tokens = {}
        self.refresh_tokens = {}
        self.tasks = {}
        self.publish_requests = {}
        # v2 持久请求事实：(runnerId, requestId) -> 请求行；同键重放返回同一结果。
        self.grab_requests = {}
        self.ledger = {}
        self.notifications = {}
        self.credit_events = {}
        self.ranking = []
        self.flags = {
            "empty_square": False,
            "fail_square_once": False,
            "login_fail_once": False,
            "next_cursor_once": False,
            "force_401_wallet_once": False,
            # v2 抢单夹具：202 轮询次数 / 网关非 JSON 5xx / 确定名额满失败
            "grab_processing_polls": 0,
            "grab_gateway_error_once": False,
            "grab_slot_full_once": False,
            "grab_rate_limited_once": False,
        }
        self.grab_attempts = []
        self.holds = {}
        self.held = {}
        self.pending_route = {}
        self.last_publish = None
        self.seed()

    # ---------- seed ----------
    def seed(self):
        self.wallets = {
            1001: {"availableCents": 93600, "frozenCents": 0},
            2001: {"availableCents": 12345, "frozenCents": 0},
            2002: {"availableCents": 8400, "frozenCents": 0},
            9001: {"availableCents": 0, "frozenCents": 0},
        }
        self.ledger = {user: [] for user in self.wallets}
        self.notifications = {user: [] for user in self.wallets}
        self.credit_events = {
            2001: [
                {"type": "SETTLE", "description": "完成结算", "delta": 2,
                 "refId": "215731113107132416", "time": "2026-10-18T18:20:00+08:00"},
                {"type": "GRAB_TIMEOUT_REVERT", "description": "抢单后超时未确认", "delta": -5,
                 "refId": "215731113107132417", "time": "2026-10-17T11:05:00+08:00"},
            ],
            1001: [], 2002: [], 9001: [],
        }
        self.ranking = [
            {"userId": "2001", "score": 96},
            {"userId": "2002", "score": 91},
            {"userId": "1001", "score": 82},
        ]
        self.ledger[1001] = [
            {"id": "9001", "time": "2026-10-18T18:20:00+08:00", "direction": "DEBIT",
             "amountCents": 900, "refType": "ESCROW", "refId": "215731113107132416",
             "bizNo": "escrow:...416", "accountType": "USER"},
            {"id": "9002", "time": "2026-10-17T15:02:00+08:00", "direction": "CREDIT",
             "amountCents": 1200, "refType": "REFUND", "refId": "215731113107132418",
             "bizNo": "refund:...418", "accountType": "USER"},
            {"id": "9003", "time": "2026-10-17T14:50:00+08:00", "direction": "DEBIT",
             "amountCents": 1200, "refType": "ESCROW", "refId": "215731113107132418",
             "bizNo": "escrow:...418", "accountType": "ESCROW"},
            {"id": "9004", "time": "2026-10-16T12:00:00+08:00", "direction": "CREDIT",
             "amountCents": 1500, "refType": "SETTLE", "refId": "215731113107132421",
             "bizNo": "settle:...421", "accountType": "USER"},
        ]
        self.ledger[2001] = [
            {"id": "9101", "time": "2026-10-18T18:20:00+08:00", "direction": "CREDIT",
             "amountCents": 1710, "refType": "SETTLE", "refId": "215731113107132421",
             "bizNo": "settle:...421", "accountType": "USER"},
            {"id": "9102", "time": "2026-10-18T18:20:00+08:00", "direction": "CREDIT",
             "amountCents": 90, "refType": "SETTLE", "refId": "215731113107132421",
             "bizNo": "settle:...421", "accountType": "COMMISSION"},
        ]
        self.notifications[1001] = [
            {"id": "9201", "errandId": "215731113107132421", "type": "SETTLED",
             "content": "任务已完成结算，悬赏已支付给跑腿。", "time": "2026-10-18T18:20:00+08:00", "read": False},
            {"id": "9202", "errandId": "215731113107132418", "type": "REFUNDED",
             "content": "任务已取消，悬赏已退回发单人。", "time": "2026-10-17T15:02:00+08:00", "read": True},
        ]
        self.notifications[2001] = [
            {"id": "9301", "errandId": "215731113107132421", "type": "SETTLED",
             "content": "你完成的任务已结算，收入已到账。", "time": "2026-10-18T18:20:00+08:00", "read": False},
        ]
        self.tasks = {}

        def add(task_id, title, status, task_type, reward, publisher, grabber="-1",
                round_no=0, history=None):
            task = {
                "id": task_id,
                "title": title,
                "status": status,
                "type": task_type,
                "rewardCents": reward,
                "slotTotal": 1,
                "slotTaken": 0 if grabber == "-1" else 1,
                "publisherId": str(publisher),
                "grabberId": str(grabber),
                "round": round_no,
                "history": history or self.history_for(status, publisher, grabber),
            }
            self.tasks[task_id] = task

        add("215731113107132416", "帮我到菜鸟驿站取一个快递", "PUBLISHED", "DELIVERY", 900, 1001)
        add("215731113107132417", "帮我代领社团活动物料", "PUBLISHED", "DELIVERY", 2500, 1001)
        add("215731113107132418", "帮我去三食堂带一杯奶茶", "PUBLISHED", "BUY", 1200, 1001)
        add("215731113107132419", "图书馆排队取复习资料", "PUBLISHED", "QUEUE", 2000, 1001)
        add("215731113107132420", "帮我打印一份彩色海报", "PUBLISHED", "OTHER", 600, 1001)
        add("215731113107132421", "把借阅的三本书还回图书馆", "DELIVERED", "DELIVERY", 1800, 1001, 2001)
        add("215731113107132422", "东门快递站代取小件包裹", "DISPUTED", "DELIVERY", 1500, 1001, 2001)
        add("215731113107132423", "帮我带一份早餐到实验楼", "LOCKED", "DELIVERY", 800, 1001, 2001)

    @staticmethod
    def history_for(status, publisher, grabber):
        steps = [
            ("DRAFT", "PUBLISHED", publisher),
            ("PUBLISHED", "LOCKED", grabber if grabber != "-1" else publisher),
        ]
        if status in ("ACCEPTED", "PICKED_UP", "DELIVERED", "DISPUTED"):
            steps.append(("LOCKED", "ACCEPTED", grabber))
        if status in ("PICKED_UP", "DELIVERED", "DISPUTED"):
            steps.append(("ACCEPTED", "PICKED_UP", grabber))
        if status in ("DELIVERED", "DISPUTED"):
            steps.append(("PICKED_UP", "DELIVERED", grabber))
        if status == "DISPUTED":
            steps.append(("DELIVERED", "DISPUTED", grabber))
        if status == "SETTLED":
            steps.append(("DELIVERED", "SETTLED", publisher))
        if status in ("CANCELLED", "REFUNDED"):
            steps.append(("PUBLISHED", status, publisher))
        order = {
            "DRAFT": 0, "PUBLISHED": 1, "LOCKED": 2, "ACCEPTED": 3,
            "PICKED_UP": 4, "DELIVERED": 5, "DISPUTED": 6, "SETTLED": 7,
            "CANCELLED": 7, "REFUNDED": 7,
        }
        steps = sorted(steps, key=lambda step: order.get(step[1], 9))
        return [
            {"time": f"2026-10-1{index % 9}T09:0{index % 10}:00+08:00",
             "from": old, "to": new, "round": 0, "operatorId": str(operator)}
            for index, (old, new, operator) in enumerate(steps)
        ]

    # ---------- helpers ----------
    def issue_login(self, user_id):
        self.seq += 1
        token = f"mock-token-{user_id}-{self.seq}"
        refresh = f"mock-refresh-{user_id}-{self.seq}"
        self.tokens[token] = user_id
        self.refresh_tokens[refresh] = user_id
        return token, refresh

    def role_of(self, user_id):
        return "ADMIN" if user_id == 9002 else ("ARBITRATOR" if user_id == 9001 else "USER")

    def user_for(self, headers):
        auth = headers.get("authorization") or headers.get("Authorization") or ""
        if not auth.startswith("Bearer "):
            return None
        return self.tokens.get(auth[7:])

    def actions_for(self, task, viewer):
        status = task["status"]
        publisher = task["publisherId"] == str(viewer)
        grabber = task["grabberId"] == str(viewer)
        if status == "PUBLISHED":
            if publisher:
                return ["CANCEL"]
            if viewer == 9001:
                return []
            return ["GRAB"]
        if status == "LOCKED":
            return ["CONFIRM"] if grabber else []
        if status == "ACCEPTED":
            actions = ["DISPUTE"] if (publisher or grabber) else []
            if grabber:
                actions.insert(0, "PICKUP")
            return actions
        if status == "PICKED_UP":
            actions = ["DISPUTE"] if (publisher or grabber) else []
            if grabber:
                actions.insert(0, "DELIVER")
            return actions
        if status == "DELIVERED":
            actions = ["DISPUTE"] if (publisher or grabber) else []
            if publisher:
                actions.insert(0, "SETTLE")
            return actions
        if status == "DISPUTED":
            return ["ARBITRATE"] if viewer == 9001 else []
        return []

    def role_for(self, task, viewer):
        if task["publisherId"] == str(viewer):
            return "PUBLISHER"
        if task["grabberId"] == str(viewer):
            return "CURRENT_RUNNER"
        if viewer == 9001:
            return "ARBITRATOR"
        return "VIEWER"

    def card(self, task, viewer):
        return {
            "id": task["id"],
            "title": task["title"],
            "status": task["status"],
            "type": task["type"],
            "rewardCents": task["rewardCents"],
            "slotTotal": task["slotTotal"],
            "slotTaken": task["slotTaken"],
            "publisherId": task["publisherId"],
            "grabberId": task["grabberId"],
            "round": task["round"],
            "role": self.role_for(task, viewer),
            "availableActions": self.actions_for(task, viewer),
        }

    def visible_tasks(self, viewer):
        return [self.card(task, viewer) for task in self.tasks.values()]

    def transition(self, task, new_status, operator):
        task["history"].append({
            "time": BASE_TIME,
            "from": task["status"],
            "to": new_status,
            "round": task["round"],
            "operatorId": str(operator),
        })
        task["status"] = new_status

    def add_ledger(self, user, direction, amount, ref_type, ref_id, account_type="USER", biz_no=None):
        self.seq += 1
        entry = {
            "id": str(self.seq),
            "time": BASE_TIME,
            "direction": direction,
            "amountCents": amount,
            "refType": ref_type,
            "refId": str(ref_id),
            "bizNo": biz_no or f"{ref_type.lower()}:{ref_id}:{self.seq}",
            "accountType": account_type,
        }
        self.ledger.setdefault(user, []).insert(0, entry)
        if direction == "CREDIT" and account_type == "USER":
            self.wallets[user]["availableCents"] += amount
        if direction == "DEBIT" and account_type == "USER":
            self.wallets[user]["availableCents"] -= amount

    def notify(self, user, errand_id, kind, content):
        self.seq += 1
        self.notifications.setdefault(user, []).insert(0, {
            "id": str(self.seq),
            "errandId": errand_id,
            "type": kind,
            "content": content,
            "time": BASE_TIME,
            "read": False,
        })

    # ---------- grab v2（持久幂等抢单请求）----------
    def grab_result(self, request_id, status, code, grabbed=False, applied_round=None,
                    replayed=False, retry_after=0, http_status=200):
        return {
            "requestId": request_id,
            "status": status,
            "code": code,
            "grabbed": grabbed,
            "appliedRound": applied_round,
            "replayed": replayed,
            "retryAfterMillis": retry_after,
            "httpStatus": http_status,
        }

    def grab_fail(self, code, request_id, http_status, message=None):
        data = self.grab_result(request_id, None, code, http_status=http_status)
        return http_status, {"code": code,
                             "message": message or GRAB_MESSAGES.get(code, code),
                             "data": data}

    def register_grab(self, viewer, errand_id, request_id, expected_round, status, code,
                      http_status, grabbed=False, pending_polls=0):
        row = {
            "requestId": request_id,
            "errandId": errand_id,
            "runnerId": viewer,
            "expectedRound": expected_round,
            "status": status,
            "code": code,
            "httpStatus": http_status,
            "grabbed": grabbed,
            "appliedRound": expected_round if grabbed else None,
            "pendingPolls": pending_polls,
        }
        self.grab_requests[(viewer, request_id)] = row
        return row

    def grab_row_response(self, row, replayed):
        data = self.grab_result(row["requestId"], row["status"], row["code"],
                                grabbed=row["grabbed"], applied_round=row["appliedRound"],
                                replayed=replayed, http_status=row["httpStatus"])
        if row["code"] == "OK":
            return 200, {"code": "OK", "message": "OK", "data": data}
        return row["httpStatus"], {"code": row["code"],
                                   "message": GRAB_MESSAGES.get(row["code"], row["code"]),
                                   "data": data}

    def grab_processing_response(self, row):
        data = self.grab_result(row["requestId"], "PROCESSING", "REQUEST_PROCESSING",
                                replayed=True, retry_after=1000, http_status=202)
        return 202, {"code": "REQUEST_PROCESSING",
                     "message": GRAB_MESSAGES["REQUEST_PROCESSING"], "data": data}

    def replay_grab(self, row):
        if row["status"] == "PROCESSING":
            return self.grab_processing_response(row)
        return self.grab_row_response(row, replayed=True)

    def apply_grab(self, task, viewer):
        self.transition(task, "LOCKED", viewer)
        task["grabberId"] = str(viewer)
        task["slotTaken"] = 1

    def resolve_processing_grab(self, row, task):
        if task is None:
            row.update(status="REJECTED", code="ERRAND_NOT_FOUND", httpStatus=404, grabbed=False)
        elif row["expectedRound"] != task["round"]:
            row.update(status="REJECTED", code="STALE_VERSION", httpStatus=409, grabbed=False)
        elif task["status"] != "PUBLISHED":
            row.update(status="REJECTED", code="SLOT_FULL", httpStatus=409, grabbed=False)
        elif task["grabberId"] == str(row["runnerId"]):
            row.update(status="REJECTED", code="ALREADY_GRABBED", httpStatus=409, grabbed=False)
        else:
            self.apply_grab(task, row["runnerId"])
            row.update(status="SUCCEEDED", code="OK", httpStatus=200, grabbed=True,
                       appliedRound=task["round"])
        return row

    @staticmethod
    def canonical_uuid(value):
        try:
            return str(uuid.UUID(value)) == value
        except (ValueError, AttributeError, TypeError):
            return False

    def grab_v2(self, task, errand_id, viewer, headers, body):
        """POST /api/errands/{id}/grab-v2：先登记请求行，再按任务事实收敛终态。"""
        request_id = (headers.get("x-request-id") or "").strip()
        if not request_id:
            return self.grab_fail("INVALID_ARGUMENT", "", 400, "X-Request-Id 必须为非空 UUID")
        if not self.canonical_uuid(request_id):
            return self.grab_fail("INVALID_ARGUMENT", request_id, 400, "X-Request-Id 必须为 UUID")
        expected_round = 0
        if isinstance(body, dict) and isinstance(body.get("expectedRound"), int):
            expected_round = body["expectedRound"]
        if expected_round < 0:
            return self.grab_fail("INVALID_ARGUMENT", request_id, 400)
        self.grab_attempts.append({"viewer": viewer, "requestId": request_id,
                                   "expectedRound": expected_round, "errandId": errand_id})

        if self.flags.get("grab_rate_limited_once"):
            # 模拟入口预算拒绝：请求行未登记、status=null，客户端应保留 requestId。
            self.flags["grab_rate_limited_once"] = False
            data = self.grab_result(request_id, None, "GRAB_RATE_LIMITED",
                                    retry_after=1000, http_status=429)
            return 429, {"code": "GRAB_RATE_LIMITED",
                         "message": GRAB_MESSAGES.get("GRAB_RATE_LIMITED", "rate limited"),
                         "data": data}

        existing = self.grab_requests.get((viewer, request_id))
        if existing is not None:
            # 同一 requestId 只允许对应同一 (errand, round)，否则按契约返回 REQUEST_CONFLICT。
            if existing["errandId"] != errand_id or existing["expectedRound"] != expected_round:
                return self.grab_fail("REQUEST_CONFLICT", request_id, 409)
            return self.replay_grab(existing)

        if self.flags["grab_gateway_error_once"]:
            # 模拟请求在登记前被网关打掉：返回非 Result 的 HTML 5xx，客户端应走恢复查询。
            self.flags["grab_gateway_error_once"] = False
            return 502, "<html><body>502 Bad Gateway</body></html>"

        if task is None:
            return self.grab_fail("ERRAND_NOT_FOUND", request_id, 404)
        if self.flags["grab_slot_full_once"]:
            self.flags["grab_slot_full_once"] = False
            row = self.register_grab(viewer, errand_id, request_id, expected_round,
                                     "REJECTED", "SLOT_FULL", 409)
            return self.grab_row_response(row, replayed=False)
        if viewer == 9001:
            row = self.register_grab(viewer, errand_id, request_id, expected_round,
                                     "REJECTED", "ROLE_NOT_ALLOWED", 403)
            return self.grab_row_response(row, replayed=False)
        if task["publisherId"] == str(viewer):
            row = self.register_grab(viewer, errand_id, request_id, expected_round,
                                     "REJECTED", "SELF_GRAB_FORBIDDEN", 403)
            return self.grab_row_response(row, replayed=False)
        if task["grabberId"] == str(viewer):
            row = self.register_grab(viewer, errand_id, request_id, expected_round,
                                     "REJECTED", "ALREADY_GRABBED", 409)
            return self.grab_row_response(row, replayed=False)
        if expected_round != task["round"]:
            row = self.register_grab(viewer, errand_id, request_id, expected_round,
                                     "REJECTED", "STALE_VERSION", 409)
            return self.grab_row_response(row, replayed=False)
        if task["status"] != "PUBLISHED":
            code = "SLOT_FULL" if task["status"] == "LOCKED" else "ERRAND_NOT_GRABBABLE"
            row = self.register_grab(viewer, errand_id, request_id, expected_round,
                                     "REJECTED", code, 409)
            return self.grab_row_response(row, replayed=False)
        polls = int(self.flags["grab_processing_polls"] or 0)
        if polls > 0:
            # 首次返回 202；后续 GET 逐次减少 pendingPolls，到 0 时按任务事实收敛。
            self.flags["grab_processing_polls"] = 0
            row = self.register_grab(viewer, errand_id, request_id, expected_round,
                                     "PROCESSING", "REQUEST_PROCESSING", 202,
                                     pending_polls=polls)
            return self.grab_processing_response(row)
        self.apply_grab(task, viewer)
        row = self.register_grab(viewer, errand_id, request_id, expected_round,
                                 "SUCCEEDED", "OK", 200, grabbed=True)
        return self.grab_row_response(row, replayed=False)

    def grab_request_query(self, task, errand_id, viewer, request_id):
        """GET /api/errands/{id}/grab-requests/{requestId}：202/网络失败后的恢复入口。"""
        if not self.canonical_uuid(request_id):
            return self.grab_fail("INVALID_ARGUMENT", request_id, 400, "X-Request-Id 必须为 UUID")
        row = self.grab_requests.get((viewer, request_id))
        if row is None or row["errandId"] != errand_id:
            return self.grab_fail("REQUEST_NOT_FOUND", request_id, 404)
        if row["status"] == "PROCESSING":
            if row["pendingPolls"] > 0:
                row["pendingPolls"] -= 1
                if row["pendingPolls"] == 0:
                    row = self.resolve_processing_grab(row, task)
                    return self.grab_row_response(row, replayed=True)
            return self.grab_processing_response(row)
        return self.grab_row_response(row, replayed=True)

    # ---------- request dispatch ----------
    def handle(self, method, path, query, headers, body):
        gate = self.hold_for(method, path)
        if gate is not None:
            return gate
        response = self._dispatch(method, path, query, headers, body)
        if response is None:
            return None
        key = self.hold_key(path)
        if key and self.holds.get(key):
            self.holds[key] = False
            self.held[key] = response
            return None
        return response

    def hold_key(self, path):
        if path == "/api/errands":
            return "list"
        if path == "/api/wallet":
            return "wallet"
        parts = [part for part in path.split("/") if part]
        if len(parts) == 4 and parts[0] == "api" and parts[1] == "errands" and parts[3] == "grab-v2":
            return "grab"
        if len(parts) == 3 and parts[0] == "api" and parts[1] == "errands":
            return "detail"
        return None

    def hold_for(self, method, path):
        return None

    def release(self, key):
        held = self.held.pop(key, None)
        if not held:
            return False
        route = self.pending_route.pop(key, None)
        if route is None:
            return False
        status, payload = held
        route.fulfill(status=status, content_type="application/json; charset=utf-8",
                      body=json.dumps(payload, ensure_ascii=False))
        return True

    def _dispatch(self, method, path, query, headers, body):
        if path == "/api/auth/ws-ticket" and method == "POST":
            return ok({"ticket": "mock-ws-ticket", "expiresInSeconds": 30})
        if path == "/api/auth/login" and method == "POST":
            payload = body or {}
            user = payload.get("userId")
            password = payload.get("password")
            if self.flags["login_fail_once"]:
                self.flags["login_fail_once"] = False
                return fail("UNAUTHORIZED", "演示口令不正确")
            if DEMO_PASSWORDS.get(user) != password:
                return fail("UNAUTHORIZED", "演示口令不正确")
            token, refresh = self.issue_login(user)
            return ok({"token": token, "accessToken": token, "refreshToken": refresh,
                       "userId": user, "role": self.role_of(user)})
        if path == "/api/auth/refresh" and method == "POST":
            refresh = (body or {}).get("refreshToken")
            # 浏览器前端用 HttpOnly cookie 传 refresh；mock 没有 Cookie jar，
            # 取最后一次登录或续期的会话，模拟两个标签页共享同一 Cookie。
            if not refresh and self.refresh_tokens:
                refresh = next(reversed(self.refresh_tokens))
            user = self.refresh_tokens.pop(refresh, None)
            if not user:
                return fail("UNAUTHORIZED", "refresh token 已失效")
            token, new_refresh = self.issue_login(user)
            return ok({"token": token, "accessToken": token, "refreshToken": new_refresh, "userId": user})
        if path == "/api/auth/logout" and method == "POST":
            auth = headers.get("authorization") or headers.get("Authorization") or ""
            if auth.startswith("Bearer "):
                user = self.tokens.pop(auth[7:], None)
                if user:
                    return ok(None)
            return fail("UNAUTHORIZED", "未登录")
        if path == "/api/health" and method == "GET":
            return ok({"status": "UP"})

        viewer = self.user_for(headers)
        if viewer is None:
            return 401, {"code": "UNAUTHORIZED", "message": "未登录", "data": None}

        if path == "/api/errands" and method == "POST":
            if viewer == 9001:
                return fail("ROLE_NOT_ALLOWED", "仲裁员不能发布任务")
            payload = body or {}
            title = str(payload.get("title") or "").strip()
            reward = int(payload.get("rewardCents") or 0)
            request_id = headers.get("x-request-id") or ""
            if request_id and request_id in self.publish_requests:
                return ok(self.publish_requests[request_id])
            if not title or reward <= 0:
                return fail("INVALID_ARGUMENT", "标题与悬赏金额必须有效")
            if self.wallets[viewer]["availableCents"] < reward:
                return fail("INSUFFICIENT_BALANCE", "可用余额不足")
            self.seq += 1
            errand_id = str(215731113107132500 + self.seq)
            self.tasks[errand_id] = {
                "id": errand_id,
                "title": title,
                "status": "PUBLISHED",
                "type": payload.get("type") or "DELIVERY",
                "rewardCents": reward,
                "slotTotal": 1,
                "slotTaken": 0,
                "publisherId": str(viewer),
                "grabberId": "-1",
                "round": 0,
                "history": [{"time": BASE_TIME, "from": "DRAFT", "to": "PUBLISHED",
                             "round": 0, "operatorId": str(viewer)}],
            }
            self.add_ledger(viewer, "DEBIT", reward, "ESCROW", errand_id)
            self.last_publish = {"title": title, "rewardCents": reward}
            data = {"errandId": errand_id, "status": "PUBLISHED", "frozenCents": reward}
            if request_id:
                self.publish_requests[request_id] = data
            return ok(data)

        if path == "/api/errands" and method == "GET":
            if self.flags["empty_square"]:
                return ok({"items": [], "nextCursor": ""})
            if self.flags["fail_square_once"]:
                self.flags["fail_square_once"] = False
                return fail("ERRAND_NOT_FOUND", "任务列表暂时不可用")
            tasks = self.visible_tasks(viewer)
            status = (query.get("status") or [None])[0]
            if status:
                tasks = [task for task in tasks if task["status"] == status]
            if self.flags["next_cursor_once"]:
                self.flags["next_cursor_once"] = False
                return ok({"items": tasks[:2], "nextCursor": "cursor-page-2"})
            cursor = (query.get("cursor") or [""])[0]
            if cursor == "cursor-page-2":
                return ok({"items": tasks[2:], "nextCursor": ""})
            size = int((query.get("size") or ["20"])[0])
            return ok({"items": tasks[:size], "nextCursor": ""})
        if path == "/api/errands/mine" and method == "GET":
            role = (query.get("role") or ["PUBLISHED_BY_ME"])[0]
            if role == "GRABBED_BY_ME":
                tasks = [task for task in self.tasks.values() if task["grabberId"] == str(viewer)]
            else:
                tasks = [task for task in self.tasks.values() if task["publisherId"] == str(viewer)]
            page = int((query.get("page") or ["0"])[0])
            size = int((query.get("size") or ["20"])[0])
            page_tasks = tasks[page * size:(page + 1) * size]
            return ok([self.card(task, viewer) for task in page_tasks])
        if path.startswith("/api/errands/"):
            parts = [part for part in path.split("/") if part]
            errand_id = parts[2]
            if len(parts) == 4 and parts[3] == "grab-v2" and method == "POST":
                return self.grab_v2(self.tasks.get(errand_id), errand_id, viewer, headers, body)
            if len(parts) == 5 and parts[3] == "grab-requests" and method == "GET":
                return self.grab_request_query(self.tasks.get(errand_id), errand_id, viewer, parts[4])
            task = self.tasks.get(errand_id)
            if task is None:
                return fail("ERRAND_NOT_FOUND", "任务不存在")
            if len(parts) == 3 and method == "GET":
                return ok(self.card(task, viewer))
            if len(parts) == 4 and parts[3] == "timeline" and method == "GET":
                return ok(task["history"])
            if len(parts) == 4 and method == "POST":
                return self._action(task, parts[3], viewer, body)
        if path == "/api/wallet" and method == "GET":
            if self.flags["force_401_wallet_once"]:
                self.flags["force_401_wallet_once"] = False
                return 401, {"code": "UNAUTHORIZED", "message": "access token 过期", "data": None}
            return ok(dict(self.wallets[viewer]))
        if path == "/api/wallet/ledger" and method == "GET":
            cursor = (query.get("cursor") or [""])[0]
            entries = self.ledger.get(viewer, [])
            if cursor:
                return ok({"items": entries[3:], "nextCursor": ""})
            return ok({"items": entries[:3], "nextCursor": "ledger-page-2" if len(entries) > 3 else ""})
        if path == "/api/credit/self" and method == "GET":
            return ok({"score": 82 if viewer != 9001 else 60, "windowDays": 30,
                       "events": self.credit_events.get(viewer, [])})
        if path == "/api/credit/ranking" and method == "GET":
            return ok(self.ranking)
        if path == "/api/notifications" and method == "GET":
            return ok(self.notifications.get(viewer, []))
        if path == "/api/notifications/unread" and method == "GET":
            count = sum(1 for item in self.notifications.get(viewer, []) if not item["read"])
            return ok({"count": count})
        if path.startswith("/api/notifications/") and path.endswith("/read") and method == "POST":
            notification_id = path.split("/")[3]
            for item in self.notifications.get(viewer, []):
                if item["id"] == notification_id:
                    item["read"] = True
                    return ok(None)
            return fail("NOT_FOUND", "消息不存在")
        return fail("NOT_FOUND", f"未模拟的接口: {method} {path}")

    def _action(self, task, action, viewer, body):
        publisher = task["publisherId"] == str(viewer)
        grabber = task["grabberId"] == str(viewer)
        if action == "grab":
            if viewer == 9001:
                return fail("ROLE_NOT_ALLOWED", "仲裁员不能参与交易")
            if publisher:
                return fail("SELF_GRAB_FORBIDDEN", "不能抢自己发布的任务")
            if task["grabberId"] == str(viewer):
                return fail("ALREADY_GRABBED", "你已经抢中该任务")
            if task["status"] != "PUBLISHED":
                return 200, {"code": "SLOT_FULL", "message": "名额已满", "data": {"code": "SLOT_FULL", "grabbed": False}}
            task["status"] = "LOCKED"
            task["grabberId"] = str(viewer)
            task["slotTaken"] = 1
            self.transition(task, "LOCKED", viewer)
            return ok({"code": "OK", "grabbed": True})
        if action == "confirm":
            if not grabber:
                return fail("NOT_CURRENT_GRABBER", "不是当前跑腿")
            if task["status"] == "ACCEPTED":
                return ok(None)
            if task["status"] != "LOCKED":
                return fail("ILLEGAL_STATE_TRANSITION", "当前状态不能确认接单")
            self.transition(task, "ACCEPTED", viewer)
            return ok(None)
        if action == "pickup":
            if not grabber or task["status"] != "ACCEPTED":
                return fail("ILLEGAL_STATE_TRANSITION", "当前状态不能取货")
            self.transition(task, "PICKED_UP", viewer)
            return ok(None)
        if action == "deliver":
            if not grabber or task["status"] != "PICKED_UP":
                return fail("ILLEGAL_STATE_TRANSITION", "当前状态不能送达")
            self.transition(task, "DELIVERED", viewer)
            return ok(None)
        if action == "settle":
            if not publisher:
                return fail("NOT_PUBLISHER", "只有发单人能确认完成")
            if task["status"] == "SETTLED":
                return ok({"result": "ALREADY_SETTLED"})
            if task["status"] != "DELIVERED":
                return fail("SETTLE_CONFLICT", "当前状态不能结算")
            self.transition(task, "SETTLED", viewer)
            amount = task["rewardCents"]
            commission = amount * 5 // 100
            runner = int(task["grabberId"])
            self.wallets[runner]["availableCents"] += amount - commission
            self.add_ledger(runner, "CREDIT", amount - commission, "SETTLE", task["id"])
            self.add_ledger(9000, "CREDIT", commission, "SETTLE", task["id"], "COMMISSION")
            self.notify(runner, task["id"], "SETTLED", f"任务已完成结算，金额 {amount} 分")
            self.credit_events.setdefault(runner, []).insert(0, {
                "type": "SETTLE", "description": "完成结算", "delta": 2,
                "refId": task["id"], "time": BASE_TIME,
            })
            return ok({"result": "SETTLED"})
        if action == "cancel":
            if not publisher:
                return fail("NOT_PUBLISHER", "只有发单人能取消")
            if task["status"] in ("CANCELLED", "REFUNDED"):
                return ok({"result": "ALREADY_REFUNDED"})
            if task["status"] != "PUBLISHED":
                return fail("REFUND_CONFLICT", "当前状态不能取消")
            self.transition(task, "CANCELLED", viewer)
            self.wallets[viewer]["availableCents"] += task["rewardCents"]
            self.add_ledger(viewer, "CREDIT", task["rewardCents"], "REFUND", task["id"])
            return ok({"result": "REFUNDED"})
        if action == "dispute":
            if not (publisher or grabber):
                return fail("FORBIDDEN", "只有当事人可以发起争议")
            if task["status"] not in ("ACCEPTED", "PICKED_UP", "DELIVERED"):
                return fail("ILLEGAL_STATE_TRANSITION", "当前状态不能发起争议")
            self.transition(task, "DISPUTED", viewer)
            return ok(None)
        if action == "arbitrate":
            if viewer != 9001:
                return fail("ROLE_NOT_ALLOWED", "只有仲裁员可以裁决")
            favor = (body or {}).get("favor")
            if favor not in ("RUNNER", "PUBLISHER"):
                return fail("INVALID_ARGUMENT", "favor 必须是 RUNNER 或 PUBLISHER")
            if task["status"] != "DISPUTED":
                return fail("SETTLE_CONFLICT", "任务不在争议状态")
            runner = int(task["grabberId"])
            if favor == "RUNNER":
                self.transition(task, "SETTLED", viewer)
                amount = task["rewardCents"]
                commission = amount * 5 // 100
                self.wallets[runner]["availableCents"] += amount - commission
                self.add_ledger(runner, "CREDIT", amount - commission, "SETTLE", task["id"])
                return ok({"result": "SETTLED_TO_RUNNER"})
            self.transition(task, "REFUNDED", viewer)
            self.wallets[int(task["publisherId"])]["availableCents"] += task["rewardCents"]
            self.add_ledger(int(task["publisherId"]), "CREDIT", task["rewardCents"], "REFUND", task["id"])
            return ok({"result": "REFUNDED_TO_PUBLISHER"})
        return fail("NOT_FOUND", f"未模拟的动作: {action}")


class QuietHandler(SimpleHTTPRequestHandler):
    def log_message(self, *_args):
        pass


def start_static_server(dist: Path):
    dist = Path(dist).resolve()
    index = dist / "index.html"
    if not index.exists():
        raise SystemExit(f"dist/index.html 不存在：{index}；请先运行 npm run build")
    handler = partial(QuietHandler, directory=str(dist))
    server = ThreadingHTTPServer(("127.0.0.1", 0), handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    return server, f"http://127.0.0.1:{server.server_address[1]}"


def attach_mock(context, state, ws_broken=False):
    """Register the mock API and a deterministic WebSocket substitute on a context."""
    context.add_init_script(WS_BROKEN if ws_broken else WS_STUB)
    context.route("**/api/**", lambda route, request: _fulfill(route, request, state))
    return state


def _fulfill(route, request, state):
    parsed = urlparse(request.url)
    query = parse_qs(parsed.query)
    headers = {key.lower(): value for key, value in request.headers.items()}
    body = None
    if request.post_data:
        try:
            body = json.loads(request.post_data)
        except json.JSONDecodeError:
            body = None
    key = state.hold_key(parsed.path)
    if key and state.holds.get(key):
        # Compute the response now, but let the test release it later.
        response = state._dispatch(request.method, parsed.path, query, headers, body)
        if response is not None:
            state.holds[key] = False
            state.held[key] = response
            state.pending_route[key] = route
            return
    result = state.handle(request.method, parsed.path, query, headers, body)
    if result is None:
        return
    status, payload = result
    if isinstance(payload, str):
        # 非 JSON 的网关错误页（模拟 5xx 被代理层截断），客户端应把它当"结果未知"。
        route.fulfill(status=status, content_type="text/html; charset=utf-8", body=payload)
        return
    route.fulfill(
        status=status,
        content_type="application/json; charset=utf-8",
        body=json.dumps(payload, ensure_ascii=False),
    )


# The hold bookkeeping lives on the state instance to keep `_fulfill` small.
MockState.pending_route = {}


def new_page(browser, base_url, state=None, viewport=None, ws_broken=False):
    state = state or MockState()
    context = browser.new_context(
        viewport=viewport or DEFAULT_VIEWPORT,
        locale="zh-CN",
        timezone_id="Asia/Shanghai",
        device_scale_factor=1,
    )
    attach_mock(context, state, ws_broken=ws_broken)
    page = context.new_page()
    page.goto(f"{base_url}/#/square", wait_until="load")
    page.wait_for_selector('[data-testid="login-form"], main#main-content', timeout=8000)
    return context, page, state


def login(page, base_url, user_id, password=None):
    """Click through the demo login form (idempotent when already logged in)."""
    password = password or DEMO_PASSWORDS[user_id]
    if page.locator('[data-testid="login-form"]').count() == 0:
        # Already logged in with another identity: sign out first.
        logout(page)
    page.locator(f'[data-testid="identity-{user_id}"]').click()
    page.locator('input#demo-password').fill(password)
    page.locator('[data-testid="login-submit"]').click()
    page.wait_for_selector("main#main-content", timeout=8000)


def logout(page):
    button = page.locator('button[aria-label="退出登录"]')
    if button.count() == 0:
        return
    button.first.click()
    page.wait_for_selector('[data-testid="login-form"]', timeout=8000)


def goto_hash(page, base_url, path):
    page.goto(f"{base_url}/#{path}", wait_until="load")
    page.wait_for_selector('main#main-content, [data-testid="login-form"]', timeout=8000)

# ===========================================================================
# Phase 9 企业级扩展 mock：认证/角色、楼栋报价、评价、争议证据、充值提现、
# 管理台（认证审核/提现审核/争议裁决/对账与 Outbox）。
# 采用「包装现有 dispatch/card/actions」的方式，不改原有抢单状态机。
# ===========================================================================

P9_USERS = {
    1001: {"username": "publisher1001", "displayName": "发单人 1001", "roles": ["USER"],
           "campusId": 1, "creditScore": 82, "verifiedStudent": True, "completedCount": 18},
    2001: {"username": "runner2001", "displayName": "跑腿 2001", "roles": ["USER"],
           "campusId": 1, "creditScore": 82, "verifiedStudent": True, "completedCount": 26},
    2002: {"username": "runner2002", "displayName": "跑腿 2002", "roles": ["USER"],
           "campusId": 1, "creditScore": 76, "verifiedStudent": True, "completedCount": 11},
    9001: {"username": "arbitrator9001", "displayName": "仲裁员 9001", "roles": ["USER", "ARBITRATOR"],
           "campusId": 1, "creditScore": 60, "verifiedStudent": False, "completedCount": 0},
    9002: {"username": "admin9002", "displayName": "管理员 9002", "roles": ["USER", "ADMIN"],
           "campusId": 1, "creditScore": 60, "verifiedStudent": True, "completedCount": 0},
    2101: {"username": "student2101", "displayName": "待认证学生 2101", "roles": ["USER"],
           "campusId": 1, "creditScore": 65, "verifiedStudent": False, "completedCount": 2},
}

P9_BUILDINGS = [
    {"id": "b-library", "name": "图书馆", "campusId": 1, "distanceMeters": 120},
    {"id": "b-canteen3", "name": "三食堂", "campusId": 1, "distanceMeters": 260},
    {"id": "b-dorm6", "name": "6 号楼", "campusId": 1, "distanceMeters": 480},
    {"id": "b-lab", "name": "实验楼", "campusId": 1, "distanceMeters": 720},
]

P9_BUILDING_MAP = {item["id"]: item for item in P9_BUILDINGS}

P9_ROLES = {uid: list(meta["roles"]) for uid, meta in P9_USERS.items()}

P9_REVIEW_SEED = [
    {"id": "r-1", "errandId": "215731113107132421", "errandTitle": "把借阅的三本书还回图书馆",
     "fromUserId": "1001", "fromDisplayName": "发单人 1001", "toUserId": "2001",
     "rating": 5, "comment": "很准时，沟通顺畅，书完好归还。", "tags": ["准时", "沟通顺畅"],
     "createdAt": BASE_TIME},
    {"id": "r-2", "errandId": "215731113107132418", "errandTitle": "帮我去三食堂带一杯奶茶",
     "fromUserId": "1001", "fromDisplayName": "发单人 1001", "toUserId": "2002",
     "rating": 4, "comment": "整体不错，稍微晚了几分钟。", "tags": ["认真负责"],
     "createdAt": BASE_TIME},
]

P9_RECON_SEED = [
    {"id": "rd-1", "bizType": "SETTLE", "bizNo": "settle:215731113107132421",
     "expectedCents": 1710, "actualCents": 1710, "diffCents": 0, "status": "RESOLVED",
     "createdAt": BASE_TIME},
    {"id": "rd-2", "bizType": "REFUND", "bizNo": "refund:215731113107418",
     "expectedCents": 1200, "actualCents": 1180, "diffCents": 20, "status": "OPEN",
     "createdAt": BASE_TIME},
]

P9_OUTBOX = {"total": 128, "pending": 3, "sent": 120, "dead": 5,
             "oldestPendingSeconds": 42,
             "byTopic": [{"topic": "errand-fund-event-v2", "pending": 3}]}


def _p9_distance(pickup_id, delivery_id):
    pickup = P9_BUILDING_MAP.get(pickup_id, {"distanceMeters": 120})
    delivery = P9_BUILDING_MAP.get(delivery_id, {"distanceMeters": 480})
    return abs(int(pickup["distanceMeters"]) - int(delivery["distanceMeters"])) + 60


def _p9_quote(reward_cents, pickup_id, delivery_id, pickup_floor, delivery_floor):
    distance = _p9_distance(pickup_id, delivery_id)
    lines = [
        {"label": "取件服务费", "amountCents": 100},
        {"label": "配送服务费", "amountCents": 150},
        {"label": "楼层服务费", "amountCents": max(0, int(pickup_floor) + int(delivery_floor)) * 20},
        {"label": "超距补贴", "amountCents": (distance // 100) * 50},
    ]
    fee = sum(item["amountCents"] for item in lines)
    reward = int(reward_cents)
    return {
        "rewardCents": reward,
        "distanceMeters": distance,
        "distanceText": f"{distance} 米",
        "pickupFloor": int(pickup_floor),
        "deliveryFloor": int(delivery_floor),
        "lines": lines,
        "feeCents": fee,
        "totalCents": reward + fee,
        "commissionCents": reward * 5 // 100,
    }


def _p9_all_reviews(self):
    reviews = []
    for items in self.p9_reviews.values():
        reviews.extend(items)
    return reviews


def _p9_profile(self, user_id):
    meta = self.p9_users.get(user_id)
    if meta is None:
        return None
    received = [item for item in _p9_all_reviews(self) if item["toUserId"] == str(user_id)]
    rating = round(sum(item["rating"] for item in received) / len(received), 1) if received else 5.0
    return {
        "userId": str(user_id),
        "username": meta["username"],
        "displayName": meta["displayName"],
        "roles": list(meta["roles"]),
        "campusId": meta["campusId"],
        "creditScore": meta["creditScore"],
        "verifiedStudent": meta["verifiedStudent"],
        "ratingAvg": rating,
        "reviewCount": len(received),
        "completedCount": meta.get("completedCount", 0),
        "joinedAt": BASE_TIME,
    }


def _p9_session(self, user_id, username, display_name):
    token, refresh = self.issue_login(user_id)
    return {"token": token, "accessToken": token, "refreshToken": refresh,
            "userId": user_id, "role": self.role_of(user_id),
            "roles": list(self.p9_users.get(user_id, {}).get("roles", ["USER"])),
            "username": username, "displayName": display_name}


def _p9_auth_viewer(self, headers):
    auth = headers.get("authorization") or ""
    if not auth.startswith("Bearer "):
        return None
    return self.tokens.get(auth[7:])


def _p9_route(self, method, path, query, headers, body):
    """返回 (status, payload)；不是 Phase 9 路由时返回 None，交回原 dispatch。"""
    parts = [part for part in path.split("/") if part]
    payload = body if isinstance(body, dict) else {}

    # ---------------- auth ----------------
    if path == "/api/auth/login" and method == "POST":
        identifier = payload.get("userId")
        username = str(payload.get("username") or "").strip()
        password = payload.get("password")
        if self.flags.get("login_fail_once"):
            self.flags["login_fail_once"] = False
            return fail("UNAUTHORIZED", "演示口令不正确")
        if identifier is None and username:
            identifier = self.p9_usernames.get(username)
            if identifier is None:
                return fail("UNAUTHORIZED", "账号或密码不正确")
        if identifier not in self.p9_users or self.p9_passwords.get(identifier) != password:
            message = "演示口令不正确" if isinstance(identifier, int) else "账号或密码不正确"
            return fail("UNAUTHORIZED", message)
        meta = self.p9_users[identifier]
        return ok(_p9_session(self, identifier, meta["username"], meta["displayName"]))

    if path == "/api/auth/register" and method == "POST":
        username = str(payload.get("username") or "").strip()
        password = str(payload.get("password") or "")
        display_name = str(payload.get("displayName") or username).strip()
        campus_id = int(payload.get("campusId") or 1)
        if len(username) < 4:
            return fail("INVALID_ARGUMENT", "账号至少 4 位")
        if username in self.p9_usernames:
            return fail("USERNAME_TAKEN", "账号已存在")
        self.seq += 1
        user_id = 5000 + self.seq
        self.p9_users[user_id] = {
            "username": username, "displayName": display_name, "roles": ["USER"],
            "campusId": campus_id, "creditScore": 60, "verifiedStudent": False,
            "completedCount": 0,
        }
        self.p9_usernames[username] = user_id
        self.p9_passwords[user_id] = password
        self.wallets[user_id] = {"availableCents": 0, "frozenCents": 0}
        self.ledger[user_id] = []
        self.notifications[user_id] = []
        self.credit_events[user_id] = []
        return ok(_p9_session(self, user_id, username, display_name))

    # ---------------- users ----------------
    if len(parts) >= 3 and parts[0] == "api" and parts[1] == "users":
        viewer = _p9_auth_viewer(self, headers)
        if viewer is None:
            return 401, {"code": "UNAUTHORIZED", "message": "未登录", "data": None}
        if parts[2] == "me" and len(parts) == 3 and method == "GET":
            profile = _p9_profile(self, viewer)
            return ok(profile) if profile else fail("USER_NOT_FOUND", "用户不存在")
        if len(parts) == 3 and method == "GET":
            try:
                target = int(parts[2])
            except ValueError:
                return fail("USER_NOT_FOUND", "用户不存在")
            profile = _p9_profile(self, target)
            return ok(profile) if profile else fail("USER_NOT_FOUND", "用户不存在")
        if len(parts) == 4 and parts[3] == "reviews" and method == "GET":
            try:
                target = str(int(parts[2]))
            except ValueError:
                return fail("USER_NOT_FOUND", "用户不存在")
            return ok([item for item in _p9_all_reviews(self) if item["toUserId"] == target])

    # ---------------- campus buildings ----------------
    if len(parts) == 4 and parts[1] == "campus" and parts[3] == "buildings" and method == "GET":
        if _p9_auth_viewer(self, headers) is None:
            return 401, {"code": "UNAUTHORIZED", "message": "未登录", "data": None}
        return ok(list(self.p9_buildings))

    # ---------------- file upload ----------------
    if path == "/api/files" and method == "POST":
        if _p9_auth_viewer(self, headers) is None:
            return 401, {"code": "UNAUTHORIZED", "message": "未登录", "data": None}
        self.seq += 1
        file_id = f"f-{self.seq}"
        return ok({"fileId": file_id, "url": f"/mock-files/{file_id}.png",
                   "fileName": "student-card.png", "size": 2048})

    # ---------------- quote ----------------
    if path == "/api/errands/quote" and method == "POST":
        if _p9_auth_viewer(self, headers) is None:
            return 401, {"code": "UNAUTHORIZED", "message": "未登录", "data": None}
        return ok(_p9_quote(
            payload.get("rewardCents") or 0,
            payload.get("pickupBuildingId") or "b-library",
            payload.get("deliveryBuildingId") or "b-dorm6",
            payload.get("pickupFloor") or 1,
            payload.get("deliveryFloor") or 1,
        ))

    # ---------------- publish（在原逻辑后补楼栋/报价字段） ----------------
    if path == "/api/errands" and method == "POST":
        response = _ORIG_DISPATCH(self, method, path, query, headers, body)
        if response and isinstance(response[1], dict) and response[1].get("code") == "OK":
            errand_id = response[1]["data"]["errandId"]
            task = self.tasks.get(errand_id)
            if task is not None:
                pickup_id = payload.get("pickupBuildingId") or "b-library"
                delivery_id = payload.get("deliveryBuildingId") or "b-dorm6"
                pickup_floor = int(payload.get("pickupFloor") or 1)
                delivery_floor = int(payload.get("deliveryFloor") or 1)
                task.update({
                    "pickupBuildingId": pickup_id, "deliveryBuildingId": delivery_id,
                    "pickupFloor": pickup_floor, "deliveryFloor": delivery_floor,
                })
                self.last_publish = {
                    "title": task["title"], "rewardCents": task["rewardCents"],
                    "pickupBuildingId": pickup_id, "deliveryBuildingId": delivery_id,
                    "pickupFloor": pickup_floor, "deliveryFloor": delivery_floor,
                    "quote": _p9_quote(task["rewardCents"], pickup_id, delivery_id, pickup_floor, delivery_floor),
                }
        return response

    # ---------------- errand reviews / dispute ----------------
    if len(parts) >= 4 and parts[0] == "api" and parts[1] == "errands":
        errand_id = parts[2]
        if len(parts) == 4 and parts[3] == "reviews":
            if method == "GET":
                return ok(list(self.p9_reviews.get(errand_id, [])))
            if method == "POST":
                viewer = _p9_auth_viewer(self, headers)
                task = self.tasks.get(errand_id)
                if viewer is None:
                    return 401, {"code": "UNAUTHORIZED", "message": "未登录", "data": None}
                if task is None:
                    return fail("ERRAND_NOT_FOUND", "任务不存在")
                try:
                    rating = int(payload.get("rating") or 0)
                except (TypeError, ValueError):
                    rating = 0
                if not 1 <= rating <= 5:
                    return fail("INVALID_ARGUMENT", "评分必须为 1–5")
                if viewer not in (int(task["publisherId"]), int(task["grabberId"])):
                    return fail("FORBIDDEN", "只有交易双方可以评价")
                if any(item["fromUserId"] == str(viewer) for item in self.p9_reviews.get(errand_id, [])):
                    return fail("ALREADY_REVIEWED", "你已评价过该任务")
                target = task["grabberId"] if viewer == int(task["publisherId"]) else task["publisherId"]
                review = {
                    "id": f"r-{self.seq + 1}", "errandId": errand_id, "errandTitle": task["title"],
                    "fromUserId": str(viewer), "fromDisplayName": self.p9_users[viewer]["displayName"],
                    "toUserId": str(target), "rating": rating,
                    "comment": str(payload.get("comment") or "").strip(),
                    "tags": list(payload.get("tags") or []), "createdAt": BASE_TIME,
                }
                self.seq += 1
                self.p9_reviews.setdefault(errand_id, []).append(review)
                return ok(review)
        if len(parts) == 4 and parts[3] == "dispute" and method == "GET":
            dispute = next(
                (item for item in self.p9_disputes.values() if item["errandId"] == errand_id),
                None,
            )
            return ok(dispute)
        if len(parts) == 5 and parts[3] == "dispute" and parts[4] == "evidence" and method == "POST":
            viewer = _p9_auth_viewer(self, headers)
            if viewer is None:
                return 401, {"code": "UNAUTHORIZED", "message": "未登录", "data": None}
            dispute = next(
                (item for item in self.p9_disputes.values() if item["errandId"] == errand_id),
                None,
            )
            if dispute is None:
                return fail("NOT_FOUND", "该任务没有进行中的争议")
            self.seq += 1
            evidence = {
                "id": f"e-{self.seq}", "uploaderId": str(viewer),
                "description": str(payload.get("description") or ""),
                "fileUrl": payload.get("fileUrl") or None,
                "fileName": payload.get("fileName") or None,
                "createdAt": BASE_TIME,
            }
            dispute["evidence"].append(evidence)
            return ok(evidence)

    # ---------------- wallet recharges / withdrawals ----------------
    if path in ("/api/wallet/recharges", "/api/wallet/withdrawals"):
        viewer = _p9_auth_viewer(self, headers)
        if viewer is None:
            return 401, {"code": "UNAUTHORIZED", "message": "未登录", "data": None}
        is_recharge = path.endswith("recharges")
        key = "p9_recharges" if is_recharge else "p9_withdrawals"
        orders = getattr(self, key)
        if method == "GET":
            return ok(list(orders.get(viewer, [])))
        if method == "POST":
            try:
                amount = int(payload.get("amountCents") or 0)
            except (TypeError, ValueError):
                amount = 0
            if amount <= 0:
                return fail("INVALID_ARGUMENT", "金额必须大于 0")
            request_id = payload.get("requestId")
            if not request_id:
                return fail("INVALID_ARGUMENT", "requestId 必填")
            previous = next((row for row in orders.get(viewer, [])
                             if row.get("requestId") == request_id), None)
            if previous:
                return ok(previous) if previous["amountCents"] == amount else fail("REQUEST_CONFLICT", "金额不同")
            self.seq += 1
            order = {
                "requestId": request_id,
                "id": f"{'rc' if is_recharge else 'wd'}-{self.seq}", "userId": str(viewer),
                "amountCents": amount, "channel": payload.get("channel") or "ALIPAY",
                "account": payload.get("account") or "alipay",
                "status": "SUCCEEDED" if is_recharge else "PENDING",
                "note": None, "createdAt": BASE_TIME, "reviewedAt": None,
                "username": self.p9_users.get(viewer, {}).get("username", f"user{viewer}"),
            }
            if is_recharge:
                self.add_ledger(viewer, "CREDIT", amount, "RECHARGE", order["id"])
            else:
                if self.wallets[viewer]["availableCents"] < amount:
                    return fail("INSUFFICIENT_BALANCE", "可用余额不足")
                self.add_ledger(viewer, "DEBIT", amount, "WITHDRAW", order["id"])
            orders.setdefault(viewer, []).insert(0, order)
            return ok(order)

    # ---------------- admin ----------------
    if path.startswith("/api/admin/"):
        viewer = _p9_auth_viewer(self, headers)
        if viewer is None:
            return 401, {"code": "UNAUTHORIZED", "message": "未登录", "data": None}
        if "ADMIN" not in self.p9_users.get(viewer, {}).get("roles", []):
            return fail("ROLE_NOT_ALLOWED", "只有管理员可以访问")
        segment = parts[2] if len(parts) > 2 else ""
        if segment == "student-verifications":
            if len(parts) == 3 and method == "GET":
                status = (query.get("status") or [""])[0]
                items = [item for item in self.p9_verifications.values()
                         if not status or item["status"] == status]
                return ok({"items": items, "nextCursor": ""})
            if len(parts) == 5 and parts[4] == "review" and method == "POST":
                record = self.p9_verifications.get(parts[3])
                if record is None:
                    return fail("NOT_FOUND", "认证申请不存在")
                decision = payload.get("decision")
                record["status"] = "APPROVED" if decision == "APPROVE" else "REJECTED"
                record["reason"] = payload.get("reason") or ""
                record["reviewedAt"] = BASE_TIME
                if record["status"] == "APPROVED" and int(record["userId"]) in self.p9_users:
                    self.p9_users[int(record["userId"])]["verifiedStudent"] = True
                return ok(record)
        if segment == "withdrawals":
            if len(parts) == 3 and method == "GET":
                status = (query.get("status") or [""])[0]
                items = []
                for uid, orders in self.p9_withdrawals.items():
                    for order in orders:
                        if not status or status == "ALL" or order["status"] == status:
                            items.append(dict(order, userId=str(uid),
                                              username=self.p9_users.get(uid, {}).get("username", f"user{uid}")))
                return ok({"items": items, "nextCursor": ""})
            if len(parts) == 5 and parts[4] in ("approve", "reject") and method == "POST":
                target = None
                for orders in self.p9_withdrawals.values():
                    for order in orders:
                        if order["id"] == parts[3]:
                            target = order
                if target is None:
                    return fail("NOT_FOUND", "提现申请不存在")
                if target["status"] != "PENDING":
                    return fail("ALREADY_REVIEWED", "该提现申请已处理")
                approved = parts[4] == "approve"
                target["status"] = "PAYING" if approved else "REJECTED"
                target["note"] = payload.get("comment") or ""
                target["reviewedAt"] = BASE_TIME
                if not approved:
                    uid = int(target["userId"])
                    self.add_ledger(uid, "CREDIT", int(target["amountCents"]), "REFUND", target["id"])
                return ok(target)
        if segment == "disputes" and len(parts) == 3 and method == "GET":
            status = (query.get("status") or [""])[0]
            items = []
            for dispute in self.p9_disputes.values():
                task = self.tasks.get(dispute["errandId"])
                enriched = dict(dispute)
                enriched["errandTitle"] = task["title"] if task else ""
                if not status or dispute["status"] == status:
                    items.append(enriched)
            return ok({"items": items, "nextCursor": ""})
        if segment == "recon-diffs" and method == "GET":
            status = (query.get("status") or [""])[0]
            return ok({"items": [item for item in self.p9_recon if not status or item["status"] == status],
                       "nextCursor": ""})
        if segment == "outbox" and method == "GET":
            return ok(dict(P9_OUTBOX))

    # ---------------- arbitration ----------------
    if path.startswith("/api/arbitration/disputes"):
        viewer = _p9_auth_viewer(self, headers)
        roles = self.p9_users.get(viewer, {}).get("roles", []) if viewer else []
        if not ({"ARBITRATOR", "ADMIN"} & set(roles)):
            return fail("ROLE_NOT_ALLOWED", "只有仲裁员/管理员可以裁决")
        if len(parts) == 4 and method == "GET":
            status = (query.get("status") or [""])[0]
            items = []
            for dispute in self.p9_disputes.values():
                task = self.tasks.get(dispute["errandId"])
                enriched = dict(dispute)
                enriched["errandTitle"] = task["title"] if task else ""
                if not status or dispute["status"] == status:
                    items.append(enriched)
            return ok(items)
        if len(parts) == 5 and parts[4] == "decide" and method == "POST":
            dispute = self.p9_disputes.get(parts[3])
            if dispute is None:
                return fail("NOT_FOUND", "争议不存在")
            if dispute["status"] != "OPEN":
                return fail("DISPUTE_CLOSED", "争议已裁决")
            favor = payload.get("favor")
            if favor not in ("RUNNER", "PUBLISHER", "SPLIT"):
                return fail("INVALID_ARGUMENT", "favor 必须是 RUNNER/PUBLISHER/SPLIT")
            task = self.tasks.get(dispute["errandId"])
            dispute["status"] = "DECIDED"
            dispute["favor"] = favor
            dispute["runnerAmountCents"] = payload.get("runnerAmountCents")
            dispute["reasonOfDecision"] = payload.get("reason") or ""
            dispute["decidedAt"] = BASE_TIME
            if task is not None:
                if favor == "PUBLISHER":
                    task["status"] = "REFUNDED"
                elif favor == "RUNNER":
                    task["status"] = "SETTLED"
                else:
                    task["status"] = "SETTLED"
            return ok({"result": "DECIDED", "status": "DECIDED"})

    # ---------------- student verification（学生本人） ----------------
    if path == "/api/student-verifications":
        viewer = _p9_auth_viewer(self, headers)
        if viewer is None:
            return 401, {"code": "UNAUTHORIZED", "message": "未登录", "data": None}
        if method == "GET":
            record = None
            for item in self.p9_verifications.values():
                if str(item["userId"]) == str(viewer):
                    record = item
            return ok(record)
        if method == "POST":
            existing = None
            for item in self.p9_verifications.values():
                if str(item["userId"]) == str(viewer) and item["status"] in ("PENDING", "APPROVED"):
                    existing = item
            if existing is not None:
                return fail("ALREADY_SUBMITTED", "已有待审核或已通过的认证申请")
            self.seq += 1
            record = {
                "id": f"sv-{self.seq}", "userId": str(viewer), "status": "PENDING",
                "studentNo": str(payload.get("studentNo") or ""),
                "realName": str(payload.get("realName") or ""),
                "college": str(payload.get("college") or ""),
                "campusId": int(payload.get("campusId") or 1),
                "evidenceUrl": payload.get("evidenceUrl") or None,
                "reason": None, "submittedAt": BASE_TIME, "reviewedAt": None,
                "username": self.p9_users.get(viewer, {}).get("username", f"user{viewer}"),
                "displayName": self.p9_users.get(viewer, {}).get("displayName", f"用户 {viewer}"),
            }
            self.p9_verifications[record["id"]] = record
            return ok(record)

    return None


def _p9_dispatch(self, method, path, query, headers, body):
    handled = _p9_route(self, method, path, query, headers, body)
    if handled is not None:
        return handled
    return _ORIG_DISPATCH(self, method, path, query, headers, body)


def _p9_seed(self):
    self.p9_users = {uid: dict(meta, userId=uid) for uid, meta in P9_USERS.items()}
    self.p9_usernames = {meta["username"]: uid for uid, meta in P9_USERS.items()}
    self.p9_passwords = dict(DEMO_PASSWORDS)
    # 9002 管理员是后加身份：钱包/流水/通知/信用桶按需补齐，避免钱包查询 KeyError。
    self.wallets.setdefault(9002, {"availableCents": 0, "frozenCents": 0})
    self.ledger.setdefault(9002, [])
    self.notifications.setdefault(9002, [])
    self.credit_events.setdefault(9002, [])
    self.p9_buildings = list(P9_BUILDINGS)
    self.p9_reviews = {}
    for review in P9_REVIEW_SEED:
        self.p9_reviews.setdefault(review["errandId"], []).append(dict(review))
    self.p9_recon = [dict(item) for item in P9_RECON_SEED]
    self.p9_files = {}
    self.p9_verifications = {
        "sv-1": {"id": "sv-1", "userId": "2101", "status": "PENDING", "studentNo": "2024010199",
                 "realName": "陈同学", "college": "计算机学院", "campusId": 1,
                 "evidenceUrl": "/mock-files/student-card.png", "reason": None,
                 "submittedAt": BASE_TIME, "reviewedAt": None,
                 "username": "student2101", "displayName": "待认证学生 2101"},
    }
    self.p9_recharges = {1001: [{"id": "rc-seed", "userId": "1001", "amountCents": 5000,
                                  "channel": "ALIPAY", "account": "alipay", "status": "COMPLETED",
                                  "note": None, "createdAt": BASE_TIME, "reviewedAt": BASE_TIME,
                                  "username": "publisher1001"}]}
    self.p9_withdrawals = {2001: [{"id": "wd-seed", "userId": "2001", "amountCents": 5000,
                                    "channel": "ALIPAY", "account": "alipay", "status": "PENDING",
                                    "note": None, "createdAt": BASE_TIME, "reviewedAt": None,
                                    "username": "runner2001"}]}
    building_pairs = [("b-library", "b-canteen3"), ("b-canteen3", "b-dorm6"),
                      ("b-library", "b-dorm6"), ("b-dorm6", "b-lab")]
    for index, task in enumerate(self.tasks.values()):
        pickup_id, delivery_id = building_pairs[index % len(building_pairs)]
        task.setdefault("pickupBuildingId", pickup_id)
        task.setdefault("deliveryBuildingId", delivery_id)
        task.setdefault("pickupFloor", 1 + index % 4)
        task.setdefault("deliveryFloor", 2 + index % 6)
    # 一个已结算任务，用于评价流程回归（发单人 1001 / 跑腿 2001）。
    extra_id = "215731113107132424"
    self.tasks[extra_id] = {
        "id": extra_id, "title": "帮我把实验报告送到 3 号楼", "status": "SETTLED",
        "type": "DELIVERY", "rewardCents": 1200, "slotTotal": 1, "slotTaken": 1,
        "publisherId": "1001", "grabberId": "2001", "round": 0,
        "history": self.history_for("SETTLED", 1001, 2001),
        "pickupBuildingId": "b-lab", "deliveryBuildingId": "b-dorm6",
        "pickupFloor": 2, "deliveryFloor": 5,
    }
    self.p9_disputes = {
        "d-422": {"id": "d-422", "errandId": "215731113107132422", "status": "OPEN",
                  "openedBy": "2001", "reason": "送达地点与约定不一致，发起人要求退款。",
                  "evidence": [{"id": "e-seed", "uploaderId": "2001",
                                "description": "已在约定地点等待 20 分钟，现场照片见附件。",
                                "fileUrl": "/mock-files/scene.png", "fileName": "scene.png",
                                "createdAt": BASE_TIME}],
                  "favor": None, "runnerAmountCents": None, "reasonOfDecision": None,
                  "decidedAt": None, "createdAt": BASE_TIME},
    }


def _p9_card(self, task, viewer):
    card = _ORIG_CARD(self, task, viewer)
    pickup_id = task.get("pickupBuildingId", "b-library")
    delivery_id = task.get("deliveryBuildingId", "b-dorm6")
    pickup = P9_BUILDING_MAP.get(pickup_id, {"id": pickup_id, "name": pickup_id})
    delivery = P9_BUILDING_MAP.get(delivery_id, {"id": delivery_id, "name": delivery_id})
    distance = _p9_distance(pickup_id, delivery_id)
    cards_reviews = self.p9_reviews.get(task["id"], [])
    card.update({
        "pickupBuilding": {"id": pickup["id"], "name": pickup["name"]},
        "deliveryBuilding": {"id": delivery["id"], "name": delivery["name"]},
        "pickupFloor": task.get("pickupFloor", 1),
        "deliveryFloor": task.get("deliveryFloor", 1),
        "distanceMeters": distance,
        "distanceText": f"{distance} 米",
        "quote": _p9_quote(task["rewardCents"], pickup_id, delivery_id,
                           task.get("pickupFloor", 1), task.get("deliveryFloor", 1)),
        "hasReviewed": any(item["fromUserId"] == str(viewer) for item in cards_reviews),
        "myReview": next((item for item in cards_reviews if item["fromUserId"] == str(viewer)), None),
        "dispute": self.p9_disputes.get(task["id"]),
    })
    return card


def _p9_actions(self, task, viewer):
    actions = list(_ORIG_ACTIONS(self, task, viewer))
    if task["status"] in ("SETTLED", "REFUNDED"):
        parties = (int(task["publisherId"]), int(task["grabberId"]))
        if viewer in parties and not any(
            item["fromUserId"] == str(viewer) for item in self.p9_reviews.get(task["id"], [])
        ):
            actions.append("REVIEW")
    return actions


def _p9_init_wrapper(self):
    _ORIG_INIT(self)
    _p9_seed(self)


_ORIG_DISPATCH = MockState._dispatch
_ORIG_CARD = MockState.card
_ORIG_ACTIONS = MockState.actions_for
_ORIG_INIT = MockState.__init__

MockState._dispatch = _p9_dispatch
MockState.card = _p9_card
MockState.actions_for = _p9_actions
MockState.__init__ = _p9_init_wrapper
