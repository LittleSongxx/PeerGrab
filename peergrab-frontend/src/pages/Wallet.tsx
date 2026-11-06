import { useState } from 'react';
import { useQueryClient } from '@tanstack/react-query';
import { formatCents, parseYuanToCents } from '../utils/money';
import type { Cents } from '../utils/money';
import { showToast } from '../utils/toast';
import LoadingSkeleton from '../components/LoadingSkeleton';
import {
  useLedgerQuery,
  useRechargesQuery,
  useWalletSummaryQuery,
  useWithdrawalsQuery,
} from '../api/queries';
import { useRechargeMutation, useWithdrawMutation } from '../api/mutations';
import type { WalletOrder } from '../api/types';

const REF_TYPE_TEXT: Record<string, string> = {
  ESCROW: '发布托管', SETTLE: '结算', REFUND: '退款',
  RECHARGE: '充值', WITHDRAW: '提现',
};
const ACCOUNT_TYPE_TEXT: Record<string, string> = {
  USER: '用户钱包', ESCROW: '平台托管户', COMMISSION: '平台佣金户',
};
const ORDER_STATUS_TEXT: Record<WalletOrder['status'], string> = {
  PENDING: '待审核', APPROVED: '已批准', REJECTED: '已驳回', COMPLETED: '已完成',
};

function OrderList({ orders, empty }: { orders: WalletOrder[]; empty: string }) {
  if (orders.length === 0) return <p className="muted">{empty}</p>;
  return (
    <ul className="order-list">
      {orders.map((order) => (
        <li key={order.id} className="order-row">
          <span>{formatCents(order.amountCents as Cents)}</span>
          <span className="muted">{order.channel || order.account || '—'}</span>
          <span className={order.status === 'REJECTED' ? 'tag red' : order.status === 'PENDING' ? 'tag amber' : 'tag green'}>
            {ORDER_STATUS_TEXT[order.status]}
          </span>
          <time dateTime={order.createdAt}>{new Date(order.createdAt).toLocaleString('zh-CN')}</time>
        </li>
      ))}
    </ul>
  );
}

/**
 * 钱包：余额 + 资金流水（无限加载）+ 充值/提现与订单记录。
 * 所有服务端状态来自 TanStack Query；资金相关 WS 事件由全局同步层失效。
 */
export default function Wallet() {
  const queryClient = useQueryClient();
  const walletQuery = useWalletSummaryQuery();
  const ledgerQuery = useLedgerQuery();
  const rechargesQuery = useRechargesQuery();
  const withdrawalsQuery = useWithdrawalsQuery();
  const rechargeMutation = useRechargeMutation();
  const withdrawMutation = useWithdrawMutation();

  const [rechargeAmount, setRechargeAmount] = useState('50');
  const [withdrawAmount, setWithdrawAmount] = useState('20');
  const [withdrawAccount, setWithdrawAccount] = useState('alipay');

  const balance = walletQuery.data ?? null;
  const ledger = (ledgerQuery.data?.pages ?? []).flatMap((page) => page.items);
  const nextCursor = ledgerQuery.hasNextPage;
  const error = walletQuery.isError || ledgerQuery.isError
    ? (walletQuery.error ?? ledgerQuery.error) instanceof Error
      ? ((walletQuery.error ?? ledgerQuery.error) as Error).message
      : '钱包加载失败，请稍后重试'
    : null;

  const submitRecharge = async () => {
    const parsed = parseYuanToCents(rechargeAmount);
    if (parsed.error || parsed.cents <= 0) {
      showToast('error', parsed.error || '请输入有效充值金额');
      return;
    }
    try {
      await rechargeMutation.mutateAsync({ amountCents: parsed.cents, channel: 'ALIPAY' });
      showToast('success', '充值申请已提交，余额实时到账。');
      await queryClient.invalidateQueries({ queryKey: ['wallet'] });
    } catch (cause) {
      showToast('error', cause instanceof Error ? cause.message : '充值失败');
    }
  };

  const submitWithdraw = async () => {
    const parsed = parseYuanToCents(withdrawAmount);
    if (parsed.error || parsed.cents <= 0) {
      showToast('error', parsed.error || '请输入有效提现金额');
      return;
    }
    if (balance && parsed.cents > Number(balance.availableCents)) {
      showToast('error', '提现金额不能超过可用余额');
      return;
    }
    try {
      await withdrawMutation.mutateAsync({ amountCents: parsed.cents, account: withdrawAccount });
      showToast('success', '提现申请已提交，等待平台审核。');
      await queryClient.invalidateQueries({ queryKey: ['wallet'] });
    } catch (cause) {
      showToast('error', cause instanceof Error ? cause.message : '提现失败');
    }
  };

  return (
    <div className="wallet-page page-stack" data-testid="wallet-page">
      <header className="page-intro">
        <div>
          <span className="page-eyebrow">收支概览</span>
          <h1>我的钱包</h1>
          <p>查看可用余额、资金流水，并发起充值 / 提现申请。</p>
        </div>
        <button className="btn btn-secondary page-intro-action" type="button"
          onClick={() => { void walletQuery.refetch(); void ledgerQuery.refetch(); }}
          disabled={walletQuery.isFetching}>
          {walletQuery.isFetching ? '刷新中…' : '刷新数据'}
        </button>
      </header>

      {error && (
        <div className="banner warn wallet-error" role="alert">
          {error} <button className="link-btn" type="button" onClick={() => { void walletQuery.refetch(); void ledgerQuery.refetch(); }}>重试</button>
        </div>
      )}

      <section className="wallet-overview" aria-label="账户余额">
        <div className="wallet-balance-primary">
          <span className="wallet-balance-label">可用余额</span>
          <strong>{balance ? formatCents(balance.availableCents) : '—'}</strong>
          <span className="wallet-balance-caption">可用于发布并托管新任务</span>
        </div>
        <div className="wallet-balance-secondary section-card">
          <span className="wallet-balance-label">冻结资金</span>
          <strong>{balance ? formatCents(balance.frozenCents) : '—'}</strong>
          <span className="wallet-balance-caption">提现审核期间或争议裁决前冻结的金额</span>
        </div>
      </section>

      <div className="wallet-money-grid">
        <section className="section-card money-form" aria-labelledby="recharge-title">
          <div className="section-heading">
            <div><span className="section-kicker">资金转入</span><h2 id="recharge-title">充值</h2></div>
          </div>
          <label htmlFor="recharge-amount">充值金额（元）</label>
          <div className="publish-money-input">
            <span aria-hidden="true">¥</span>
            <input id="recharge-amount" data-testid="recharge-amount" inputMode="decimal"
              value={rechargeAmount} onChange={(event) => setRechargeAmount(event.target.value)} />
            <span>元</span>
          </div>
          <button type="button" className="btn btn-primary" data-testid="recharge-submit"
            disabled={rechargeMutation.isPending} onClick={() => void submitRecharge()}>
            {rechargeMutation.isPending ? '提交中…' : '提交充值'}
          </button>
          <div className="order-block" data-testid="recharge-orders">
            <h3>充值记录</h3>
            <OrderList orders={rechargesQuery.data ?? []} empty="暂无充值记录。" />
          </div>
        </section>

        <section className="section-card money-form" aria-labelledby="withdraw-title">
          <div className="section-heading">
            <div><span className="section-kicker">资金转出</span><h2 id="withdraw-title">提现</h2></div>
          </div>
          <label htmlFor="withdraw-amount">提现金额（元）</label>
          <div className="publish-money-input">
            <span aria-hidden="true">¥</span>
            <input id="withdraw-amount" data-testid="withdraw-amount" inputMode="decimal"
              value={withdrawAmount} onChange={(event) => setWithdrawAmount(event.target.value)} />
            <span>元</span>
          </div>
          <label htmlFor="withdraw-account">到账方式</label>
          <select id="withdraw-account" data-testid="withdraw-account"
            value={withdrawAccount} onChange={(event) => setWithdrawAccount(event.target.value)}>
            <option value="alipay">支付宝</option>
            <option value="bank">银行卡</option>
          </select>
          <button type="button" className="btn btn-secondary" data-testid="withdraw-submit"
            disabled={withdrawMutation.isPending} onClick={() => void submitWithdraw()}>
            {withdrawMutation.isPending ? '提交中…' : '提交提现'}
          </button>
          <div className="order-block" data-testid="withdraw-orders">
            <h3>提现记录</h3>
            <OrderList orders={withdrawalsQuery.data ?? []} empty="暂无提现记录。" />
          </div>
        </section>
      </div>

      <section className="section-card wallet-ledger" aria-labelledby="wallet-ledger-title">
        <div className="section-heading">
          <div>
            <span className="section-kicker">交易记录</span>
            <h2 id="wallet-ledger-title">资金流水</h2>
            <p>每笔资金动作分别记录转出和入账，包括平台托管账户。</p>
          </div>
          {!ledgerQuery.isLoading && <span className="section-count">已显示 {ledger.length} 笔记录</span>}
        </div>

        {ledgerQuery.isLoading && <LoadingSkeleton variant="table" rows={4} label="正在加载钱包…" />}
        {!ledgerQuery.isLoading && ledger.length === 0 && (
          <div className="empty-state wallet-empty">
            <span className="empty-state-icon" aria-hidden="true">◎</span>
            <h3>还没有交易记录</h3>
            <p>发布任务或完成跑腿后，流水会显示在这里。</p>
          </div>
        )}
        {ledger.length > 0 && (
          <div className="table-scroll">
            <table className="ledger-table">
              <thead>
                <tr><th scope="col">时间</th><th scope="col">方向</th><th scope="col">金额</th><th scope="col">账户</th><th scope="col">类型</th><th scope="col">关联任务</th></tr>
              </thead>
              <tbody>
                {ledger.map((entry) => {
                  const incoming = entry.direction === 'CREDIT';
                  const hasErrand = ['ESCROW', 'SETTLE', 'REFUND'].includes(entry.refType);
                  const accountType = entry.accountType;
                  return (
                    <tr key={entry.id}>
                      <td className="wallet-ledger-time">{new Date(entry.time).toLocaleString('zh-CN')}</td>
                      <td><span className={incoming ? 'wallet-direction is-credit' : 'wallet-direction is-debit'}>{incoming ? '入账' : '转出'}</span></td>
                      <td className={incoming ? 'wallet-amount credit' : 'wallet-amount debit'}>
                        {incoming ? '+' : '-'}{formatCents(entry.amountCents)}
                      </td>
                      <td>
                        <span className={`wallet-account${accountType ? ` is-${accountType.toLowerCase()}` : ''}`}>
                          {ACCOUNT_TYPE_TEXT[accountType] ?? accountType ?? '—'}
                        </span>
                      </td>
                      <td>{REF_TYPE_TEXT[entry.refType] ?? entry.refType}</td>
                      <td>{hasErrand ? <a href={`#/detail/${entry.refId}`}>#{String(entry.refId).slice(-8)}</a> : <span className="muted">—</span>}</td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
        )}
        {ledger.length > 0 && (
          <p className="wallet-ledger-note">
            平台账户（平台托管户、平台佣金户）的资金动作只用于展示资金轨迹，不代表个人余额变动。
          </p>
        )}
        {(nextCursor || ledgerQuery.isFetchNextPageError) && !ledgerQuery.isLoading && (
          <div className="mine-load-more">
            {ledgerQuery.isFetchNextPageError && <p className="banner warn" role="alert">后续流水加载失败，请重试</p>}
            <button className="btn btn-secondary" type="button" disabled={ledgerQuery.isFetchingNextPage}
              onClick={() => void ledgerQuery.fetchNextPage()}>
              {ledgerQuery.isFetchingNextPage ? '加载中…' : '加载更多流水'}
            </button>
          </div>
        )}
      </section>
    </div>
  );
}
