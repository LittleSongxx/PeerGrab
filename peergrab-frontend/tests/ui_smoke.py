# -*- coding: utf-8 -*-
"""PeerGrab 前端 mock 验收：用确定性 mock API + 真实浏览器回归 UI 契约。

不依赖后端、数据库或 MQ；默认直接对 `dist/` 起静态服务器，
因此 CI 只需要 `npm run build` + Playwright。真实后端链路见 `live_smoke.py`。

用法：
  python3 tests/ui_smoke.py --dist dist --output verification/local-ui
"""

from __future__ import annotations

import argparse
import json
import traceback
from datetime import datetime, timezone, timedelta
from pathlib import Path

from playwright.sync_api import Error as PlaywrightError, sync_playwright

import mock_api

TESTS_DIR = Path(__file__).resolve().parent
DEFAULT_DIST = TESTS_DIR.parent / "dist"

RESULTS = []


def expect(condition, message):
    if not condition:
        raise AssertionError(message)


def text_of(page, selector, timeout=6000):
    page.wait_for_selector(selector, timeout=timeout)
    return page.locator(selector).first.inner_text().strip()


def body_text(page):
    return page.locator("body").inner_text()


def pending_grab_keys(page):
    return page.evaluate(
        "Object.keys(sessionStorage).filter((key) => key.startsWith('peergrab_grab_request'))"
    )


def first_grab_card(page):
    page.wait_for_selector('[data-testid="errand-card"]', timeout=8000)
    return page.locator('[data-testid="errand-card"]').filter(
        has=page.locator('[data-testid="action-grab"]')
    ).first


def wait_toast(page, contains=None, timeout=8000):
    if contains:
        # 同时可能有多条 toast（旧的一条还没消失），要扫描全部而不是只看第一条。
        page.wait_for_function(
            """(needle) => Array.from(document.querySelectorAll('[data-testid="toast"]'))
                .some((node) => node.textContent.includes(needle))""",
            arg=contains,
            timeout=timeout,
        )
        return contains
    page.wait_for_selector('[data-testid="toast"]', timeout=timeout)
    return page.locator('[data-testid="toast"]').last.inner_text()


def open_app(browser, base, user=1001, viewport=None, ws_broken=False, configure=None):
    state = mock_api.MockState()
    if configure:
        configure(state)
    context, page, state = mock_api.new_page(
        browser, base, state, viewport=viewport, ws_broken=ws_broken
    )
    if user is not None:
        mock_api.login(page, base, user)
    return context, page, state


CASES = []


def case(fn):
    CASES.append(fn)
    return fn


@case
def login_page_renders(browser, base):
    context, page, _ = open_app(browser, base, user=None)
    try:
        expect(page.locator('[data-testid="login-form"]').count() == 1, "登录表单应存在")
        expect(page.locator('[data-testid^="identity-"]').count() == 5, "应有 5 个演示身份（含 9002 管理员）")
        expect(page.locator('[data-testid="identity-9002"]').count() == 1, "应有 9002 管理员身份")
        expect("PeerGrab" in page.locator("body").inner_text(), "登录页应展示品牌")
    finally:
        context.close()


@case
def login_rejects_wrong_password(browser, base):
    context, page, state = open_app(
        browser, base, user=None, configure=lambda s: s.flags.__setitem__("login_fail_once", True)
    )
    try:
        page.locator('[data-testid="identity-1001"]').click()
        page.locator("input#demo-password").fill("wrong-password")
        page.locator('[data-testid="login-submit"]').click()
        page.wait_for_selector('[role="alert"]', timeout=6000)
        expect("口令" in page.locator('[role="alert"]').first.inner_text(), "错误口令应显示提示")
        expect(page.locator('[data-testid="login-form"]').count() == 1, "失败后仍停留在登录页")
    finally:
        context.close()


@case
def publisher_square_and_nav(browser, base):
    context, page, _ = open_app(browser, base, 1001)
    try:
        expect(page.locator('[data-testid="square-page"]').count() == 1, "应进入任务广场")
        page.wait_for_selector('[data-testid="errand-card"]', timeout=8000)
        cards = page.locator('[data-testid="errand-card"]')
        expect(cards.count() >= 5, f"广场应有至少 5 张任务卡，实际 {cards.count()}")
        expect("¥936.00" in body_text(page), "顶栏应显示发单人余额 ¥936.00")
        expect(page.locator('[data-testid="nav-square"]').get_attribute("aria-current") == "page", "广场应为当前导航")
    finally:
        context.close()


@case
def runner_identity_balance(browser, base):
    context, page, _ = open_app(browser, base, 2001)
    try:
        expect("¥123.45" in body_text(page), "跑腿 2001 余额应为 ¥123.45")
        expect(page.locator('[data-testid="nav-square"]').count() == 1, "跑腿应看到广场导航")
    finally:
        context.close()


@case
def arbitrator_cannot_grab_or_publish(browser, base):
    context, page, _ = open_app(browser, base, 9001)
    try:
        expect(page.locator('[data-testid="nav-publish"]').count() == 0, "仲裁员不应看到发布入口")
        expect(page.locator('[data-testid="action-grab"]').count() == 0, "仲裁员不应看到抢单按钮")
        expect("¥0.00" in body_text(page), "仲裁员零余额账户应展示 ¥0.00")
    finally:
        context.close()


@case
def square_search_filters(browser, base):
    context, page, _ = open_app(browser, base, 1001)
    try:
        page.wait_for_selector('[data-testid="errand-card"]', timeout=8000)
        before = page.locator('[data-testid="errand-card"]').count()
        page.locator('[data-testid="square-search"]').fill("奶茶")
        page.wait_for_timeout(150)
        after = page.locator('[data-testid="errand-card"]').count()
        expect(after == 1, f"搜索“奶茶”应只剩 1 张卡，实际 {after}")
        expect(before > after, "搜索应减少卡片数量")
        page.locator('[data-testid="square-search"]').fill("")
        page.wait_for_timeout(150)
        expect(page.locator('[data-testid="errand-card"]').count() == before, "清空搜索应恢复列表")
    finally:
        context.close()


@case
def square_available_filter(browser, base):
    context, page, _ = open_app(browser, base, 2001)
    try:
        page.wait_for_selector('[data-testid="errand-card"]', timeout=8000)
        page.get_by_role("button", name="我可接单").click()
        page.wait_for_timeout(150)
        cards = page.locator('[data-testid="errand-card"]')
        expect(cards.count() >= 5, f"跑腿“我可接单”应有任务，实际 {cards.count()}")
        expect(page.locator('[data-testid="action-grab"]').count() >= 5, "可接单任务应显示抢单按钮")
    finally:
        context.close()


@case
def square_pagination(browser, base):
    context, page, _ = open_app(
        browser, base, 1001, configure=lambda s: s.flags.__setitem__("next_cursor_once", True)
    )
    try:
        page.wait_for_selector('[data-testid="errand-card"]')
        first_page = page.locator('[data-testid="errand-card"]').count()
        expect(first_page == 2, f"第一页应为 2 张卡，实际 {first_page}")
        page.get_by_role("button", name="加载更多任务").click()
        page.wait_for_function(
            "document.querySelectorAll('[data-testid=\"errand-card\"]').length >= 5", timeout=6000
        )
        expect(page.locator('[data-testid="errand-card"]').count() >= 5, "加载更多后卡片应增加")
    finally:
        context.close()


@case
def square_empty_state(browser, base):
    context, page, _ = open_app(
        browser, base, 1001, configure=lambda s: s.flags.__setitem__("empty_square", True)
    )
    try:
        page.wait_for_selector("text=暂时没有开放任务", timeout=6000)
        expect(page.get_by_role("link", name="发布任务").count() >= 1, "空态应提供发布入口")
    finally:
        context.close()


@case
def square_error_retry(browser, base):
    context, page, _ = open_app(
        browser, base, 1001, configure=lambda s: s.flags.__setitem__("fail_square_once", True)
    )
    try:
        page.wait_for_selector("text=任务加载失败", timeout=6000)
        page.get_by_role("button", name="重新加载").click()
        page.wait_for_selector('[data-testid="errand-card"]', timeout=6000)
        expect(page.locator('[data-testid="errand-card"]').count() >= 5, "重试后应恢复列表")
    finally:
        context.close()


@case
def square_skeleton_then_cards(browser, base):
    state = mock_api.MockState()
    state.holds["list"] = True
    context, page, state = mock_api.new_page(browser, base, state)
    try:
        mock_api.login(page, base, 1001)
        page.wait_for_selector('[data-testid="skeleton"]', timeout=6000)
        expect(page.locator('[data-testid="errand-card"]').count() == 0, "加载中不应已有卡片")
        expect(state.release("list"), "应能释放被挂起的列表响应")
        page.wait_for_selector('[data-testid="errand-card"]', timeout=6000)
    finally:
        context.close()


@case
def publish_amount_validation(browser, base):
    context, page, _ = open_app(browser, base, 1001)
    try:
        mock_api.goto_hash(page, base, "/publish")
        page.locator("#publish-title").fill("帮我带一杯咖啡")
        page.locator("[data-testid=publish-reward]").fill("1.005")
        page.wait_for_timeout(120)
        expect("两位小数" in body_text(page), "超过两位小数应给出明确提示")
        expect(page.locator("[data-testid=publish-submit]").is_disabled(), "非法金额应禁用提交")
        page.locator("[data-testid=publish-reward]").fill("0")
        page.wait_for_timeout(120)
        expect("必须大于 0" in body_text(page), "0 元应给出提示")
        page.locator("[data-testid=publish-reward]").fill("15.5")
        page.wait_for_timeout(120)
        expect("¥15.50" in body_text(page), "预览应显示 ¥15.50")
    finally:
        context.close()


@case
def publish_success_updates_wallet(browser, base):
    context, page, state = open_app(browser, base, 1001)
    try:
        mock_api.goto_hash(page, base, "/publish")
        page.locator("#publish-title").fill("帮我打印课堂讲义")
        page.locator("[data-testid=publish-reward]").fill("12.34")
        page.locator("[data-testid=publish-submit]").click()
        wait_toast(page, "任务已发布并完成资金托管")
        expect(state.last_publish is not None, "mock 应收到发布请求")
        expect(state.last_publish["rewardCents"] == 1234, f"请求分为 {state.last_publish['rewardCents']}")
        mock_api.goto_hash(page, base, "/wallet")
        page.wait_for_selector('[data-testid="wallet-page"]')
        expect("¥923.66" in body_text(page), "发布后余额应为 936.00 - 12.34 = ¥923.66")
    finally:
        context.close()


@case
def publish_success_shows_server_escrow_instead_of_stale_preview(browser, base):
    context, page, _ = open_app(browser, base, 1001)
    try:
        def published_response(route, request):
            if request.method != "POST":
                route.fallback()
                return
            route.fulfill(status=200, content_type="application/json", body=json.dumps({
                "code": "OK", "message": "OK",
                "data": {"errandId": "published-with-original-quote", "status": "PUBLISHED",
                         "frozenCents": "300"},
            }))

        context.route("**/api/errands", published_response)
        mock_api.goto_hash(page, base, "/publish")
        page.locator("#publish-title").fill("沿用原报价的发布重试")
        page.locator("[data-testid=publish-reward]").fill("12.34")
        page.locator("[data-testid=publish-submit]").click()
        wait_toast(page, "任务已发布并完成资金托管")
        expect("¥3.00 已托管" in body_text(page), "成功提示必须使用服务端实际托管金额")
    finally:
        context.close()


@case
def grab_confirm_flow(browser, base):
    context, page, _ = open_app(browser, base, 2001)
    try:
        page.wait_for_selector('[data-testid="errand-card"]', timeout=8000)
        card = page.locator('[data-testid="errand-card"]').filter(
            has=page.locator('[data-testid="action-grab"]')
        ).first
        card.locator('[data-testid="action-grab"]').click()
        wait_toast(page, "抢单成功")
        page.wait_for_selector("text=待确认", timeout=6000)
        expect(page.locator('[data-testid="action-confirm"]').count() >= 1, "抢中后应出现确认接单按钮")
    finally:
        context.close()


@case
def grab_v2_persists_request_id_before_post(browser, base):
    state = mock_api.MockState()
    state.holds["grab"] = True
    context, page, state = mock_api.new_page(browser, base, state)
    try:
        mock_api.login(page, base, 2001)
        first_grab_card(page).locator('[data-testid="action-grab"]').click()
        # POST 已被 mock 挂起：请求键必须在此之前落盘，刷新/重试才能用同一 ID 恢复。
        page.wait_for_function(
            "Object.keys(sessionStorage).some((key) => key.startsWith('peergrab_grab_request'))",
            timeout=5000,
        )
        expect(state.release("grab"), "应能释放被挂起的 /grab-v2 响应")
        wait_toast(page, "抢单成功")
        page.wait_for_selector("text=待确认", timeout=6000)
        expect(not pending_grab_keys(page), "终态后应清理持久请求键")
    finally:
        context.close()


@case
def grab_v2_processing_polls_same_request(browser, base):
    context, page, state = open_app(
        browser, base, 2001,
        configure=lambda s: s.flags.__setitem__("grab_processing_polls", 2),
    )
    try:
        first_grab_card(page).locator('[data-testid="action-grab"]').click()
        wait_toast(page, "抢单成功")
        page.wait_for_selector("text=待确认", timeout=6000)
        rows = list(state.grab_requests.values())
        expect(len(rows) == 1, f"202 轮询应只登记 1 个请求，实际 {len(rows)}")
        expect(rows[0]["status"] == "SUCCEEDED", f"请求应收敛为 SUCCEEDED，实际 {rows[0]['status']}")
        expect(not pending_grab_keys(page), "终态后应清理持久请求键")
    finally:
        context.close()


@case
def grab_v2_recovers_from_gateway_error(browser, base):
    context, page, state = open_app(
        browser, base, 2001,
        configure=lambda s: s.flags.__setitem__("grab_gateway_error_once", True),
    )
    try:
        first_grab_card(page).locator('[data-testid="action-grab"]').click()
        wait_toast(page, "抢单成功")
        page.wait_for_selector("text=待确认", timeout=6000)
        expect(len(state.grab_requests) == 1, f"补发后应只有 1 条登记，实际 {len(state.grab_requests)}")
    finally:
        context.close()


@case
def grab_v2_transient_429_keeps_request_id(browser, base):
    context, page, state = open_app(
        browser, base, 2001,
        configure=lambda s: s.flags.__setitem__("grab_rate_limited_once", True),
    )
    try:
        first_grab_card(page).locator('[data-testid="action-grab"]').click()
        wait_toast(page, "当前抢单请求过多")
        expect(pending_grab_keys(page), "登记前的瞬时 429 应保留持久请求键")
        first_id = state.grab_attempts[0]["requestId"]
        expect(state.grab_attempts[0]["expectedRound"] == 0, "POST 必须携带 expectedRound")
        first_grab_card(page).locator('[data-testid="action-grab"]').click()
        wait_toast(page, "抢单成功")
        expect(len(state.grab_attempts) == 2, f"第二次应重试一次，实际 {len(state.grab_attempts)} 次")
        expect(state.grab_attempts[1]["requestId"] == first_id, "瞬时失败重试必须复用同一 requestId")
        expect(not pending_grab_keys(page), "终态后应清理持久请求键")
    finally:
        context.close()


@case
def grab_v2_slot_full_then_new_request_succeeds(browser, base):
    context, page, state = open_app(
        browser, base, 2001,
        configure=lambda s: s.flags.__setitem__("grab_slot_full_once", True),
    )
    try:
        first_grab_card(page).locator('[data-testid="action-grab"]').click()
        wait_toast(page, "名额已满")
        page.wait_for_timeout(300)
        expect(not pending_grab_keys(page), "确定失败后应按契约清理旧请求键")
        first_keys = set(state.grab_requests.keys())
        expect(len(first_keys) == 1, f"应登记 1 条失败请求，实际 {len(first_keys)}")
        # 契约：确定失败后由用户换新 requestId 重新发起
        first_grab_card(page).locator('[data-testid="action-grab"]').click()
        wait_toast(page, "抢单成功")
        second_keys = set(state.grab_requests.keys())
        # 旧请求行作为历史保留，关键是第二次抢单登记了一个全新的 requestId。
        expect(len(second_keys - first_keys) == 1, "第二次抢单应登记新的 requestId")
    finally:
        context.close()


@case
def grab_v2_replay_is_idempotent(browser, base):
    context, page, _ = open_app(browser, base, 2001)
    try:
        result = page.evaluate(
            """async () => {
              const refreshed = await (await fetch('/api/auth/refresh', {
                method: 'POST',
                credentials: 'same-origin',
                headers: { 'Content-Type': 'application/json' },
                body: '{}',
              })).json();
              const token = refreshed.data.accessToken;
              const requestId = '00000000-0000-4000-8000-000000000001';
              const url = '/api/errands/215731113107132416/grab-v2';
              const init = {
                method: 'POST',
                headers: {
                  Authorization: 'Bearer ' + token,
                  'Content-Type': 'application/json',
                  'X-Request-Id': requestId,
                },
                body: JSON.stringify({ expectedRound: 0 }),
              };
              const first = await (await fetch(url, init)).json();
              const second = await (await fetch(url, init)).json();
              const card = await (await fetch('/api/errands/215731113107132416', {
                headers: { Authorization: 'Bearer ' + token },
              })).json();
              return { first, second, slotTaken: card.data.slotTaken };
            }"""
        )
        expect(result["first"]["code"] == "OK", f"首次抢单应成功：{result}")
        expect(result["second"]["code"] == "OK", f"重放应返回同一成功：{result}")
        expect(result["second"]["data"]["replayed"] is True, f"重放应标记 replayed：{result}")
        expect(
            result["first"]["data"]["requestId"] == result["second"]["data"]["requestId"],
            f"重放 requestId 应一致：{result}",
        )
        expect(result["slotTaken"] == 1, f"重放不应二次占名额：{result}")
    finally:
        context.close()


@case
def detail_recovers_pending_grab_request(browser, base):
    state = mock_api.MockState()
    request_id = "00000000-0000-4000-8000-000000000002"
    errand_id = "215731113107132416"
    state.register_grab(2001, errand_id, request_id, 0, "PROCESSING",
                        "REQUEST_PROCESSING", 202, pending_polls=1)
    context, page, state = mock_api.new_page(browser, base, state)
    try:
        mock_api.login(page, base, 2001)
        # 模拟"上次抢单 202 后刷新"：持久键还在，详情页应主动用 GET 恢复。
        page.evaluate(
            """([key, value]) => sessionStorage.setItem(key, value)""",
            [f"peergrab_grab_request:2001:{errand_id}",
             json.dumps({"requestId": request_id, "round": 0})],
        )
        mock_api.goto_hash(page, base, f"/detail/{errand_id}")
        wait_toast(page, "上次抢单已成功")
        page.wait_for_selector('[data-testid="action-confirm"]', timeout=6000)
    finally:
        context.close()


@case
def detail_publisher_settle(browser, base):
    context, page, _ = open_app(browser, base, 1001)
    try:
        mock_api.goto_hash(page, base, "/detail/215731113107132421")
        page.wait_for_selector('[data-testid="detail-page"]')
        expect("还回图书馆" in page.locator("h1").first.inner_text(), "详情标题应正确")
        page.locator('[data-testid="action-settle"]').click()
        wait_toast(page, "确认完成（结算）成功")
        page.wait_for_selector("text=已结算", timeout=6000)
    finally:
        context.close()


@case
def detail_runner_actions(browser, base):
    context, page, _ = open_app(browser, base, 2001)
    try:
        mock_api.goto_hash(page, base, "/detail/215731113107132421")
        page.wait_for_selector('[data-testid="detail-page"]')
        expect(page.locator('[data-testid="action-settle"]').count() == 0, "跑腿不应看到结算按钮")
        expect(page.locator('[data-testid="action-dispute"]').count() == 1, "跑腿应能看到争议按钮")
    finally:
        context.close()


@case
def detail_arbitration(browser, base):
    context, page, _ = open_app(browser, base, 9001)
    try:
        mock_api.goto_hash(page, base, "/detail/215731113107132422")
        page.wait_for_selector('[data-testid="detail-page"]')
        page.locator('[data-testid="action-arbitrate"]').click()
        page.get_by_role("button", name="支持跑腿 · 结算悬赏").click()
        wait_toast(page, "仲裁完成")
        page.wait_for_selector("text=已结算", timeout=6000)
    finally:
        context.close()


@case
def detail_late_response_guard(browser, base):
    state = mock_api.MockState()
    state.holds["detail"] = True
    context, page, state = mock_api.new_page(browser, base, state)
    try:
        mock_api.login(page, base, 1001)
        mock_api.goto_hash(page, base, "/detail/215731113107132421")  # held
        page.wait_for_selector('[data-testid="skeleton"]', timeout=6000)
        mock_api.goto_hash(page, base, "/detail/215731113107132416")
        page.wait_for_function(
            "document.querySelector('h1') && document.querySelector('h1').textContent.includes('取一个快递')",
            timeout=6000,
        )
        expect(state.release("detail"), "应能释放被挂起的详情响应")
        page.wait_for_timeout(300)
        title = page.locator("h1").first.inner_text()
        expect("还回图书馆" not in title, f"迟到响应覆盖了当前详情：{title!r}")
    finally:
        context.close()


@case
def wallet_page_and_pagination(browser, base):
    context, page, _ = open_app(browser, base, 1001)
    try:
        mock_api.goto_hash(page, base, "/wallet")
        page.wait_for_selector('[data-testid="wallet-page"]')
        expect("¥936.00" in body_text(page), "钱包应显示可用余额")
        rows = page.locator(".ledger-table tbody tr")
        page.wait_for_selector(".ledger-table tbody tr")
        expect(rows.count() >= 2, f"流水应至少有 2 行，实际 {rows.count()}")
        expect("平台佣金户" in body_text(page), "流水应标注平台账户类型")
        page.get_by_role("button", name="加载更多流水").click()
        page.wait_for_timeout(200)
        expect(page.locator(".ledger-table tbody tr").count() >= 3, "加载更多后流水应增加")
    finally:
        context.close()


@case
def wallet_401_refreshes_session(browser, base):
    context, page, state = open_app(
        browser, base, 2001, configure=lambda s: s.flags.__setitem__("force_401_wallet_once", True)
    )
    try:
        mock_api.goto_hash(page, base, "/wallet")
        page.wait_for_selector('[data-testid="wallet-page"]')
        page.wait_for_selector("text=¥123.45", timeout=6000)
        expect(page.locator('[data-testid="login-form"]').count() == 0, "401 刷新后不应被登出")
        expect(len(state.tokens) >= 2, "应发生过一次 refresh")
    finally:
        context.close()


@case
def credit_page(browser, base):
    context, page, _ = open_app(browser, base, 2001)
    try:
        mock_api.goto_hash(page, base, "/credit")
        page.wait_for_selector('[data-testid="credit-page"]')
        expect("82" in body_text(page), "信用分应显示 82")
        expect("完成结算" in body_text(page), "信用记录应包含结算事件")
        expect(body_text(page).count("我") >= 1, "排行榜应高亮当前用户")
    finally:
        context.close()


@case
def notifications_mark_read(browser, base):
    context, page, _ = open_app(browser, base, 1001)
    try:
        mock_api.goto_hash(page, base, "/notifications")
        page.wait_for_selector('[data-testid="notifications-page"]')
        expect(page.locator(".notice-item").count() == 2, "应显示 2 条消息")
        page.get_by_role("button", name="未读 1").click() if page.get_by_role(
            "button", name="未读 1"
        ).count() else page.locator(".notice-tabs .tab").nth(1).click()
        page.wait_for_timeout(150)
        expect(page.locator(".notice-item.is-unread").count() == 1, "未读筛选应有 1 条未读")
        page.get_by_role("button", name="标为已读").first.click()
        page.wait_for_timeout(200)
        expect(page.locator(".notice-item.is-unread").count() == 0, "标记后应为 0 条未读")
    finally:
        context.close()


@case
def ws_degraded_pill(browser, base):
    context, page, _ = open_app(browser, base, 2001, ws_broken=True)
    try:
        page.wait_for_selector('[data-testid="ws-degraded"]', timeout=6000)
        expect("实时已降级" in text_of(page, '[data-testid="ws-degraded"]'), "降级提示文案")
    finally:
        context.close()


@case
def mobile_no_horizontal_overflow(browser, base):
    context, page, _ = open_app(browser, base, 2001, viewport=mock_api.MOBILE_VIEWPORT)
    try:
        overflow = page.evaluate(
            "document.documentElement.scrollWidth - document.documentElement.clientWidth"
        )
        expect(overflow <= 1, f"390px 广场横向溢出 {overflow}px")
        mock_api.goto_hash(page, base, "/detail/215731113107132416")
        page.wait_for_selector('[data-testid="detail-page"]')
        overflow = page.evaluate(
            "document.documentElement.scrollWidth - document.documentElement.clientWidth"
        )
        expect(overflow <= 1, f"390px 详情横向溢出 {overflow}px")
    finally:
        context.close()


@case
def mobile_drawer_focus_trap(browser, base):
    context, page, _ = open_app(browser, base, 2001, viewport=mock_api.MOBILE_VIEWPORT)
    try:
        page.locator('[data-testid="nav-menu-button"]').click()
        page.wait_for_selector('[data-testid="sidebar"].sidebar-open')
        inside = page.evaluate(
            "(() => { const sb = document.querySelector('[data-testid=sidebar]');"
            " return sb && sb.contains(document.activeElement); })()"
        )
        expect(inside, "抽屉打开后焦点应进入侧栏")
        page.keyboard.press("Escape")
        page.wait_for_function(
            "!document.querySelector('[data-testid=sidebar]').classList.contains('sidebar-open')"
        )
        page.wait_for_function(
            "document.activeElement && document.activeElement.getAttribute('data-testid') === 'nav-menu-button'",
            timeout=3000,
        )
    finally:
        context.close()


@case
def accessibility_baseline(browser, base):
    context, page, _ = open_app(browser, base, 1001)
    try:
        skip = page.locator("a.skip-link")
        expect(skip.count() == 1, "应有跳到主要内容链接")
        expect(skip.get_attribute("href") == "#main-content", "skip-link 应指向主内容")
        expect(page.locator("main#main-content").get_attribute("tabindex") == "-1", "主内容应可聚焦")
        expect(page.locator("main#main-content").count() == 1, "主内容 landmark 应存在")
    finally:
        context.close()


@case
def unknown_route_falls_back_to_square(browser, base):
    context, page, _ = open_app(browser, base, 1001)
    try:
        mock_api.goto_hash(page, base, "/not-a-page")
        page.wait_for_selector('[data-testid="square-page"]', timeout=6000)
    finally:
        context.close()


@case
def console_errors_are_clean(browser, base):
    errors = []
    context, page, _ = open_app(browser, base, 2001)
    try:
        page.on("console", lambda msg: errors.append(msg.text) if msg.type == "error" else None)
        mock_api.goto_hash(page, base, "/square")
        mock_api.goto_hash(page, base, "/detail/215731113107132416")
        page.wait_for_selector('[data-testid="detail-page"]')
        mock_api.goto_hash(page, base, "/wallet")
        page.wait_for_selector('[data-testid="wallet-page"]')
        ignored = ("favicon", "Failed to load resource", "WebSocket")
        unexpected = [text for text in errors if not any(part in text for part in ignored)]
        expect(not unexpected, f"存在 console error: {unexpected[:5]}")
    finally:
        context.close()



# ============================================================
# Phase 9 新页面/新角色/新表单的 mock UI 契约回归
# ============================================================

@case
def register_page_creates_account(browser, base):
    context, page, state = open_app(browser, base, user=None)
    try:
        page.get_by_role("link", name="注册新账号").click()
        page.wait_for_selector('[data-testid="register-form"]', timeout=6000)
        page.locator('[data-testid="register-username"]').fill("newuser01")
        page.locator('[data-testid="register-display-name"]').fill("新同学")
        page.locator('[data-testid="register-password"]').fill("secret12")
        page.locator('[data-testid="register-submit"]').click()
        page.wait_for_selector('[data-testid="square-page"]', timeout=8000)
        expect(any(meta["username"] == "newuser01" for meta in state.p9_users.values()),
               "注册应写入 mock 用户表")
    finally:
        context.close()


@case
def role_guard_blocks_admin_for_user(browser, base):
    context, page, _ = open_app(browser, base, 2001)
    try:
        mock_api.goto_hash(page, base, "/admin")
        page.wait_for_selector('[data-testid="square-page"]', timeout=8000)
        expect(page.locator('[data-testid="admin-page"]').count() == 0, "非 ADMIN 不应看到管理台")
        expect(page.locator('[data-testid="nav-admin"]').count() == 0, "非 ADMIN 不应看到管理入口")
    finally:
        context.close()




@case
def admin_identity_separation(browser, base):
    context, page, _ = open_app(browser, base, 9001)
    try:
        expect(page.locator('[data-testid="nav-admin"]').count() == 0, "9001 仲裁员不应看到管理入口")
        mock_api.goto_hash(page, base, "/admin")
        page.wait_for_selector('[data-testid="square-page"]', timeout=8000)
        expect(page.locator('[data-testid="admin-page"]').count() == 0, "9001 访问 /admin 应被重定向")
        mock_api.login(page, base, 9002)
        page.wait_for_selector('[data-testid="nav-admin"]', timeout=8000)
        mock_api.goto_hash(page, base, "/admin")
        page.wait_for_selector('[data-testid="admin-page"]', timeout=8000)
        expect("管理工作台" in body_text(page), "9002 应进入管理台")
    finally:
        context.close()

@case
def admin_verification_review(browser, base):
    context, page, state = open_app(browser, base, 9002)
    try:
        mock_api.goto_hash(page, base, "/admin/verifications")
        page.wait_for_selector('[data-testid="admin-page"]', timeout=8000)
        page.wait_for_selector('[data-testid="admin-verification-row"]', timeout=8000)
        page.locator('[data-testid="admin-approve-verification"]').first.click()
        wait_toast(page, "认证已通过")
        expect(state.p9_verifications["sv-1"]["status"] == "APPROVED", "认证应被批准")
    finally:
        context.close()


@case
def admin_withdrawal_review(browser, base):
    context, page, state = open_app(browser, base, 9002)
    try:
        mock_api.goto_hash(page, base, "/admin/withdrawals")
        page.wait_for_selector('[data-testid="admin-withdrawal-row"]', timeout=8000)
        page.locator('[data-testid="admin-approve-withdrawal"]').first.click()
        wait_toast(page, "审核通过，出款处理中")
        expect(state.p9_withdrawals[2001][0]["status"] == "PAYING", "提现应被批准")
    finally:
        context.close()


@case
def admin_dispute_decide(browser, base):
    context, page, state = open_app(browser, base, 9002)
    try:
        mock_api.goto_hash(page, base, "/admin/disputes")
        page.wait_for_selector('[data-testid="admin-dispute-row"]', timeout=8000)
        page.locator('[data-testid^="admin-decide-"]').first.click()
        page.wait_for_selector('[data-testid="admin-decide-form"]', timeout=6000)
        page.locator('[data-testid="admin-decide-reason"]').fill("证据显示双方均有责任，按分摊处理。")
        page.locator('[data-testid="admin-decide-submit"]').click()
        wait_toast(page, "裁决已提交")
        expect(state.p9_disputes["d-422"]["status"] == "DECIDED", "争议应被裁决")
    finally:
        context.close()


@case
def admin_recon_and_outbox(browser, base):
    context, page, _ = open_app(browser, base, 9002)
    try:
        mock_api.goto_hash(page, base, "/admin/recon")
        page.wait_for_selector('[data-testid="admin-outbox-stats"]', timeout=8000)
        expect("PENDING" in body_text(page), "Outbox 卡片应展示 PENDING 状态")
        page.wait_for_selector('[data-testid="admin-recon-row"]', timeout=8000)
        expect(page.locator('[data-testid="admin-recon-row"]').count() >= 1, "应展示对账差异行")
    finally:
        context.close()


@case
def wallet_recharge_and_withdraw(browser, base):
    context, page, state = open_app(browser, base, 1001)
    try:
        mock_api.goto_hash(page, base, "/wallet")
        page.wait_for_selector('[data-testid="wallet-page"]')
        expect("¥936.00" in body_text(page), "初始余额应为 ¥936.00")
        page.locator('[data-testid="recharge-amount"]').fill("50")
        page.locator('[data-testid="recharge-submit"]').click()
        wait_toast(page, "充值已到账")
        page.wait_for_function("document.body.innerText.includes('¥986.00')", timeout=6000)
        page.locator('[data-testid="withdraw-amount"]').fill("10")
        page.locator('[data-testid="withdraw-submit"]').click()
        wait_toast(page, "提现申请已提交")
        page.wait_for_function("document.body.innerText.includes('¥976.00')", timeout=6000)
        expect(page.locator('[data-testid="recharge-orders"] .order-row').count() >= 2,
               "充值记录应包含新订单")
        expect(page.locator('[data-testid="withdraw-orders"] .order-row').count() >= 1,
               "提现记录应包含新订单")
    finally:
        context.close()


@case
def wallet_replays_lost_payment_after_reload(browser, base):
    context, page, state = open_app(browser, base, 1001)
    try:
        mock_api.goto_hash(page, base, "/wallet")
        seen = []

        def drop_first_response(route):
            if route.request.method != "POST":
                route.fallback()
                return
            payload = route.request.post_data_json
            seen.append(payload)
            if len(seen) > 1:
                route.fallback()
                return
            state.handle("POST", "/api/wallet/recharges", {}, route.request.headers, payload)
            route.abort("connectionreset")

        page.route("**/api/wallet/recharges", drop_first_response)
        page.get_by_test_id("recharge-amount").fill("7")
        page.get_by_test_id("recharge-submit").click()
        page.wait_for_function("sessionStorage.getItem('peergrab_payment:1001:recharge') !== null")
        page.wait_for_function("!document.querySelector('[data-testid=recharge-submit]').disabled")
        page.reload()
        page.get_by_test_id("recharge-amount").fill("8")
        page.get_by_test_id("recharge-submit").click()
        wait_toast(page, "上一笔结果待确认")
        page.get_by_test_id("recharge-amount").fill("7")
        page.get_by_test_id("recharge-submit").click()
        wait_toast(page, "充值已到账")
        expect(len(seen) == 2 and seen[0] == seen[1], "重试应复用原请求键和金额")
        expect(state.wallets[1001]["availableCents"] == 94300, "第一次提交和重试只应入账一次")
        expect(page.evaluate("sessionStorage.getItem('peergrab_payment:1001:recharge')") is None,
               "明确完成后应清理待确认请求键")
    finally:
        context.close()


@case
def wallet_cache_drops_previous_user_on_tab_switch(browser, base):
    context, page, state = open_app(browser, base, 1001, ws_broken=True)
    try:
        mock_api.goto_hash(page, base, "/wallet")
        page.wait_for_selector("text=¥936.00")
        other = context.new_page()
        mock_api.goto_hash(other, base, "/")
        state.holds["wallet"] = True
        page.get_by_test_id("recharge-amount").fill("1")
        with page.expect_request(lambda request: request.url.endswith("/api/wallet"), timeout=6000):
            page.get_by_test_id("recharge-submit").click()
        for _ in range(10):
            if "wallet" in state.pending_route:
                break
            page.wait_for_timeout(50)
        expect("wallet" in state.pending_route, "应捕获切换前的钱包响应")
        expect(any(value in page.locator(".wallet-balance-primary").inner_text() for value in ("¥936.00", "¥937.00")),
               "切换前钱包应已展示旧账号余额")

        mock_api.login(other, base, 2001)
        mock_api.goto_hash(other, base, "/wallet")
        other.wait_for_selector("text=¥123.45")
        # Return to the wallet without reloading this tab's transport and query cache.
        page.evaluate("window.location.hash = '/wallet'")
        page.wait_for_selector("text=¥123.45")
        try:
            state.release("wallet")
        except PlaywrightError:
            # The browser may already have canceled the previous session's request.
            pass
        expect(all(value not in body_text(page) for value in ("¥936.00", "¥937.00")), "旧账户的钱包数据不得覆盖新账户")
        expect("¥123.45" in body_text(page), "当前标签应读取新账户的数据")
    finally:
        context.close()


@case
def publish_quote_and_buildings(browser, base):
    context, page, state = open_app(browser, base, 1001)
    try:
        mock_api.goto_hash(page, base, "/publish")
        page.wait_for_function(
            "document.querySelector('[data-testid=publish-pickup-building]') && document.querySelector('[data-testid=publish-pickup-building]').options.length >= 2",
            timeout=8000,
        )
        page.locator('[data-testid="publish-pickup-building"]').select_option("b-lab")
        page.locator('[data-testid="publish-delivery-building"]').select_option("b-dorm6")
        page.locator('[data-testid="publish-pickup-floor"]').fill("2")
        page.locator('[data-testid="publish-delivery-floor"]').fill("5")
        page.locator("#publish-title").fill("把实验器材送到 6 号楼")
        page.locator('[data-testid="publish-reward"]').fill("12")
        page.wait_for_selector('[data-testid="quote-panel"]', timeout=6000)
        expect("费用明细" in body_text(page), "应展示实时费用明细")
        expect("合计" in body_text(page), "应展示费用合计")
        page.locator('[data-testid="publish-submit"]').click()
        wait_toast(page, "任务已发布并完成资金托管")
        expect(state.last_publish is not None, "mock 应收到发布请求")
        expect(state.last_publish["pickupBuildingId"] == "b-lab", "发布应携带取件楼栋")
        expect(state.last_publish["deliveryFloor"] == 5, "发布应携带送达楼层")
    finally:
        context.close()


@case
def detail_dispute_evidence(browser, base):
    context, page, state = open_app(browser, base, 2001)
    try:
        mock_api.goto_hash(page, base, "/detail/215731113107132422")
        page.wait_for_selector('[data-testid="dispute-panel"]', timeout=8000)
        page.locator('[data-testid="dispute-evidence-text"]').fill("补充说明：现场照片与沟通记录已上传。")
        page.locator('[data-testid="dispute-evidence-submit"]').click()
        wait_toast(page, "证据已提交")
        expect(len(state.p9_disputes["d-422"]["evidence"]) >= 2, "争议证据应增加")
    finally:
        context.close()


@case
def detail_review_flow(browser, base):
    context, page, state = open_app(browser, base, 2001)
    try:
        mock_api.goto_hash(page, base, "/detail/215731113107132424")
        page.wait_for_selector('[data-testid="detail-page"]', timeout=8000)
        page.wait_for_selector('[data-testid="review-panel"]', timeout=8000)
        page.locator('[data-testid="action-review"]').click()
        page.wait_for_selector('[data-testid="review-dialog"]', timeout=6000)
        page.locator('[data-testid="review-comment"]').fill("合作顺利，下次还找你。")
        page.locator('[data-testid="review-submit"]').click()
        wait_toast(page, "评价已提交")
        expect(len(state.p9_reviews.get("215731113107132424", [])) == 1, "mock 应收到一条评价")
        page.wait_for_function(
            "document.body.innerText.includes('合作顺利')", timeout=6000
        )
    finally:
        context.close()


@case
def verification_submit_flow(browser, base):
    context, page, state = open_app(browser, base, 2001)
    try:
        mock_api.goto_hash(page, base, "/verifications")
        page.wait_for_selector('[data-testid="verification-form"]', timeout=8000)
        page.locator('[data-testid="verification-student-no"]').fill("2024010101")
        page.locator('[data-testid="verification-real-name"]').fill("林同学")
        page.locator('[data-testid="verification-college"]').fill("计算机学院")
        page.locator('[data-testid="verification-submit"]').click()
        wait_toast(page, "认证材料已提交")
        records = [item for item in state.p9_verifications.values()
                   if str(item["userId"]) == "2001"]
        expect(records and records[0]["status"] == "PENDING", "认证记录应为 PENDING")
        page.wait_for_function("document.body.innerText.includes('审核中')", timeout=6000)
    finally:
        context.close()


@case
def profile_page_shows_reviews(browser, base):
    context, page, _ = open_app(browser, base, 1001)
    try:
        mock_api.goto_hash(page, base, "/users/2001")
        page.wait_for_selector('[data-testid="profile-page"]', timeout=8000)
        expect("跑腿 2001" in body_text(page), "主页应展示用户名称")
        expect("很准时" in body_text(page), "主页应展示收到的评价")
    finally:
        context.close()


@case
def square_shows_buildings_and_quote(browser, base):
    context, page, _ = open_app(browser, base, 1001)
    try:
        page.wait_for_selector('[data-testid="errand-card"]', timeout=8000)
        text = body_text(page)
        expect("图书馆" in text and "→" in text, "任务卡应展示取送楼栋与路线")
        expect("费用合计" in text, "任务卡应展示报价合计")
    finally:
        context.close()



def run_case(fn, browser, base):
    name = fn.__name__
    try:
        fn(browser, base)
        RESULTS.append({"name": name, "ok": True, "detail": ""})
        print(f"PASS {name}")
    except Exception as exc:  # noqa: BLE001 - report every failure instead of aborting
        detail = "".join(traceback.format_exception_only(type(exc), exc)).strip()
        RESULTS.append({"name": name, "ok": False, "detail": detail})
        print(f"FAIL {name}: {detail}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--dist", default=str(DEFAULT_DIST), help="前端构建产物目录（默认 peergrab-frontend/dist）")
    parser.add_argument("--base", default="", help="已运行的静态服务器地址；为空时脚本自己起服务器")
    parser.add_argument("--output", default=str(TESTS_DIR.parent / "verification" / "local-ui"))
    parser.add_argument("--only", default="", help="只跑名称包含该子串的用例")
    args = parser.parse_args()

    server = None
    base = args.base
    if not base:
        server, base = mock_api.start_static_server(Path(args.dist))

    selected = [fn for fn in CASES if not args.only or args.only in fn.__name__]
    try:
        with sync_playwright() as playwright:
            browser = playwright.chromium.launch(headless=True)
            for fn in selected:
                run_case(fn, browser, base)
            browser.close()
    finally:
        if server:
            server.shutdown()

    summary = {
        "total": len(RESULTS),
        "passed": sum(1 for result in RESULTS if result["ok"]),
        "failed": sum(1 for result in RESULTS if not result["ok"]),
    }
    report = {
        "suite": "ui-mock",
        "generatedAt": datetime.now(timezone(timedelta(hours=8))).isoformat(timespec="seconds"),
        "base": base,
        "results": RESULTS,
        "summary": summary,
    }
    output = Path(args.output)
    output.mkdir(parents=True, exist_ok=True)
    report_path = output / "ui-mock-report.json"
    report_path.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(summary, ensure_ascii=False))
    print(f"report: {report_path}")
    return 0 if summary["failed"] == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())
