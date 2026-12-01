import { useState } from 'react';
import { NavLink, Outlet } from 'react-router-dom';
import {
  useAdminDisputesQuery,
  useAdminOutboxQuery,
  useAdminReconQuery,
  useAdminVerificationsQuery,
  useAdminWithdrawalsQuery,
} from '../api/queries';
import {
  useDecideDisputeMutation,
  useReviewVerificationMutation,
  useReviewWithdrawalMutation,
} from '../api/mutations';
import type { AdminVerification, AdminWithdrawal } from '../api/client';
import type { ReconDiff } from '../api/types';
import { formatCents, parseYuanToCents } from '../utils/money';
import { showToast } from '../utils/toast';
import LoadingSkeleton from '../components/LoadingSkeleton';
import UiIcon from '../components/UiIcon';

const STATUS_LABEL: Record<string, string> = {
  PENDING: '待处理', APPROVED: '已批准', REJECTED: '已驳回', PAYING: '出款中',
  FAILED: '出款失败', CANCELLED: '已取消', COMPLETED: '已完成', OPEN: '待仲裁', DECIDED: '已裁决',
};

function statusTag(status: string) {
  if (['APPROVED', 'COMPLETED', 'DECIDED'].includes(status)) return 'tag green';
  if (['REJECTED', 'FAILED'].includes(status)) return 'tag red';
  return 'tag amber';
}

/** 管理工作台外壳：四个子页面共享角色守卫与顶部标签导航。 */
export function AdminLayout() {
  return (
    <div className="page-stack admin-page" data-testid="admin-page">
      <header className="page-intro">
        <div>
          <span className="page-eyebrow">ADMIN CONSOLE</span>
          <h1>管理工作台</h1>
          <p>学生认证审核、提现审核、争议裁决与对账/Outbox 观测。</p>
        </div>
        <span className="tag blue"><UiIcon name="shield" size={14} /> 仅 ADMIN 可见</span>
      </header>
      <nav className="admin-tabs" aria-label="管理功能">
        <NavLink to="/admin/verifications" data-testid="admin-tab-verifications">认证审核</NavLink>
        <NavLink to="/admin/withdrawals" data-testid="admin-tab-withdrawals">提现审核</NavLink>
        <NavLink to="/admin/disputes" data-testid="admin-tab-disputes">争议裁决</NavLink>
        <NavLink to="/admin/recon" data-testid="admin-tab-recon">对账与 Outbox</NavLink>
      </nav>
      <Outlet />
    </div>
  );
}

const VERIFICATION_STATUSES = ['PENDING', 'APPROVED', 'REJECTED', 'ALL'];
const WITHDRAWAL_STATUSES = ['PENDING', 'PAYING', 'APPROVED', 'FAILED', 'REJECTED', 'CANCELLED', 'ALL'];

function useStatusFilter(options = VERIFICATION_STATUSES) {
  const [status, setStatus] = useState('PENDING');
  const buttons = options.map((value) => (
    <button key={value} type="button" className={status === value ? 'active' : ''}
      aria-pressed={status === value} onClick={() => setStatus(value)}>
      {value === 'ALL' ? '全部' : STATUS_LABEL[value] ?? value}
    </button>
  ));
  return { status, filterButtons: buttons };
}

// ---------------------------------------------------------------------------
// 学生认证审核
// ---------------------------------------------------------------------------
export function AdminVerifications() {
  const { status, filterButtons } = useStatusFilter();
  const query = useAdminVerificationsQuery(status === 'ALL' ? '' : status);
  const mutation = useReviewVerificationMutation();
  const rows: AdminVerification[] = query.data?.items ?? [];

  const decide = async (row: AdminVerification, decision: 'APPROVE' | 'REJECT') => {
    try {
      await mutation.mutateAsync({ id: row.id, decision, reason: decision === 'APPROVE' ? '材料齐全' : '材料不清晰' });
      showToast('success', decision === 'APPROVE' ? '认证已通过' : '认证已驳回');
    } catch (error) {
      showToast('error', error instanceof Error ? error.message : '操作失败');
    }
  };

  return (
    <section className="section-card" data-testid="admin-verifications-table">
      <div className="section-heading">
        <div><span className="section-kicker">VERIFICATION</span><h2>学生认证审核</h2></div>
        <div className="admin-filter">{filterButtons}</div>
      </div>
      {query.isLoading ? <LoadingSkeleton variant="table" rows={4} label="正在加载认证申请…" /> : rows.length === 0 ? (
        <p className="muted">当前筛选下没有认证申请。</p>
      ) : (
        <div className="table-scroll">
          <table className="admin-table">
            <thead>
              <tr><th>用户</th><th>学号</th><th>姓名</th><th>院系</th><th>材料</th><th>状态</th><th>操作</th></tr>
            </thead>
            <tbody>
              {rows.map((row) => (
                <tr key={row.id} data-testid="admin-verification-row">
                  <td>{row.displayName || row.username}<br /><span className="muted">#{row.userId}</span></td>
                  <td>{row.studentNo}</td>
                  <td>{row.realName}</td>
                  <td>{row.college}</td>
                  <td>{row.evidenceUrl ? <a href={row.evidenceUrl} target="_blank" rel="noreferrer">查看</a> : '—'}</td>
                  <td><span className={statusTag(row.status)}>{STATUS_LABEL[row.status] ?? row.status}</span></td>
                  <td>
                    {row.status === 'PENDING' ? (
                      <div className="admin-actions">
                        <button type="button" className="btn btn-primary btn-small" data-testid="admin-approve-verification"
                          disabled={mutation.isPending} onClick={() => void decide(row, 'APPROVE')}>通过</button>
                        <button type="button" className="btn btn-secondary btn-small" data-testid="admin-reject-verification"
                          disabled={mutation.isPending} onClick={() => void decide(row, 'REJECT')}>驳回</button>
                      </div>
                    ) : <span className="muted">已处理</span>}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </section>
  );
}

// ---------------------------------------------------------------------------
// 提现审核
// ---------------------------------------------------------------------------
export function AdminWithdrawals() {
  const { status, filterButtons } = useStatusFilter(WITHDRAWAL_STATUSES);
  const query = useAdminWithdrawalsQuery(status);
  const mutation = useReviewWithdrawalMutation();
  const rows: AdminWithdrawal[] = query.data?.items ?? [];

  const decide = async (row: AdminWithdrawal, decision: 'APPROVE' | 'REJECT') => {
    try {
      const result = await mutation.mutateAsync({ id: row.id, decision, reason: decision === 'APPROVE' ? '审核通过' : '未通过审核' });
      const status = result.status;
      showToast(status === 'FAILED' ? 'error' : 'success',
        status === 'PAYING' ? '审核通过，出款处理中' : STATUS_LABEL[status] ?? status);
    } catch (error) {
      showToast('error', error instanceof Error ? error.message : '操作失败');
    }
  };

  return (
    <section className="section-card" data-testid="admin-withdrawals-table">
      <div className="section-heading">
        <div><span className="section-kicker">WITHDRAWAL</span><h2>提现审核</h2></div>
        <div className="admin-filter">{filterButtons}</div>
      </div>
      {query.isLoading ? <LoadingSkeleton variant="table" rows={3} label="正在加载提现申请…" /> : rows.length === 0 ? (
        <p className="muted">当前筛选下没有提现申请。</p>
      ) : (
        <div className="table-scroll">
          <table className="admin-table">
            <thead><tr><th>用户</th><th>金额</th><th>到账方式</th><th>状态</th><th>申请时间</th><th>操作</th></tr></thead>
            <tbody>
              {rows.map((row) => (
                <tr key={row.id} data-testid="admin-withdrawal-row">
                  <td>{row.username}<br /><span className="muted">#{row.userId}</span></td>
                  <td>{formatCents(row.amountCents)}</td>
                  <td>模拟出款</td>
                  <td><span className={statusTag(row.status)}>{STATUS_LABEL[row.status] ?? row.status}</span></td>
                  <td>{new Date(row.createdAt).toLocaleString('zh-CN')}</td>
                  <td>
                    {row.status === 'PENDING' ? (
                      <div className="admin-actions">
                        <button type="button" className="btn btn-primary btn-small" data-testid="admin-approve-withdrawal"
                          disabled={mutation.isPending} onClick={() => void decide(row, 'APPROVE')}>通过</button>
                        <button type="button" className="btn btn-secondary btn-small" data-testid="admin-reject-withdrawal"
                          disabled={mutation.isPending} onClick={() => void decide(row, 'REJECT')}>驳回</button>
                      </div>
                    ) : <span className="muted">已处理</span>}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </section>
  );
}

// ---------------------------------------------------------------------------
// 争议裁决
// ---------------------------------------------------------------------------
export function AdminDisputes() {
  const [status, setStatus] = useState('OPEN');
  const query = useAdminDisputesQuery(status);
  const mutation = useDecideDisputeMutation();
  const [selected, setSelected] = useState<string | null>(null);
  const [favor, setFavor] = useState<'RUNNER' | 'PUBLISHER' | 'SPLIT'>('RUNNER');
  const [amount, setAmount] = useState('10');
  const [reason, setReason] = useState('');
  const rows = query.data?.items ?? [];

  const submit = async (disputeId: string) => {
    if (!reason.trim()) {
      showToast('error', '请填写裁决理由');
      return;
    }
    const parsed = parseYuanToCents(amount);
    if (favor === 'SPLIT' && parsed.error) {
      showToast('error', parsed.error);
      return;
    }
    try {
      await mutation.mutateAsync({
        disputeId,
        favor,
        runnerAmountCents: favor === 'SPLIT' ? parsed.cents : undefined,
        reason: reason.trim(),
      });
      showToast('success', '裁决已提交，资金与通知将按结果处理。');
      setSelected(null);
      setReason('');
    } catch (error) {
      showToast('error', error instanceof Error ? error.message : '裁决失败');
    }
  };

  return (
    <section className="section-card" data-testid="admin-disputes-table">
      <div className="section-heading">
        <div><span className="section-kicker">DISPUTE</span><h2>争议队列</h2><p>核对双方证据后裁决托管资金去向。</p></div>
        <div className="admin-filter">
          {['OPEN', 'DECIDED', 'ALL'].map((value) => (
            <button key={value} type="button" className={status === value ? 'active' : ''}
              aria-pressed={status === value} onClick={() => setStatus(value)}>
              {value === 'ALL' ? '全部' : STATUS_LABEL[value] ?? value}
            </button>
          ))}
        </div>
      </div>
      {query.isLoading ? <LoadingSkeleton variant="table" rows={3} label="正在加载争议…" /> : rows.length === 0 ? (
        <p className="muted">当前筛选下没有争议任务。</p>
      ) : (
        <div className="table-scroll">
          <table className="admin-table">
            <thead><tr><th>任务</th><th>状态</th><th>证据</th><th>发起人</th><th>发起原因</th><th>操作</th></tr></thead>
            <tbody>
              {rows.map((dispute) => (
                <tr key={dispute.id} data-testid="admin-dispute-row">
                  <td>
                    <a href={`#/detail/${dispute.errandId}`}>{dispute.errandTitle ?? `#${String(dispute.errandId).slice(-8)}`}</a>
                  </td>
                  <td><span className={statusTag(dispute.status)}>{STATUS_LABEL[dispute.status] ?? dispute.status}</span></td>
                  <td>{dispute.evidence.length} 份</td>
                  <td>#{String(dispute.openedBy).slice(-6)}</td>
                  <td>{dispute.reason || '—'}</td>
                  <td>
                    {dispute.status === 'OPEN' ? (
                      <button type="button" className="btn btn-secondary btn-small"
                        data-testid={`admin-decide-${dispute.id}`}
                        onClick={() => setSelected(selected === dispute.id ? null : dispute.id)}>
                        {selected === dispute.id ? '收起' : '裁决'}
                      </button>
                    ) : <span className="muted">{dispute.favor ?? '已裁决'}</span>}
                    {selected === dispute.id && (
                      <div className="decide-form" data-testid="admin-decide-form">
                        <label>裁决结果
                          <select value={favor} onChange={(event) => setFavor(event.target.value as 'RUNNER' | 'PUBLISHER' | 'SPLIT')}>
                            <option value="RUNNER">支持跑腿（全额结算）</option>
                            <option value="PUBLISHER">支持发单人（全额退款）</option>
                            <option value="SPLIT">分摊（跑腿拿部分）</option>
                          </select>
                        </label>
                        {favor === 'SPLIT' && (
                          <label>跑腿金额（元）
                            <input data-testid="admin-decide-amount" value={amount}
                              onChange={(event) => setAmount(event.target.value)} />
                          </label>
                        )}
                        <label>裁决理由
                          <textarea rows={2} data-testid="admin-decide-reason" value={reason}
                            onChange={(event) => setReason(event.target.value)} />
                        </label>
                        <button type="button" className="btn btn-primary btn-small" data-testid="admin-decide-submit"
                          disabled={mutation.isPending} onClick={() => void submit(dispute.id)}>
                          {mutation.isPending ? '提交中…' : '提交裁决'}
                        </button>
                      </div>
                    )}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </section>
  );
}

// ---------------------------------------------------------------------------
// 对账差异 + Outbox
// ---------------------------------------------------------------------------
function OutboxCard({ label, value, hint }: { label: string; value: number | string; hint?: string }) {
  return (
    <div className="metric-card">
      <span>{label}</span>
      <strong>{value}</strong>
      {hint && <small className="muted">{hint}</small>}
    </div>
  );
}

export function AdminRecon() {
  const outboxQuery = useAdminOutboxQuery();
  const reconQuery = useAdminReconQuery('');
  const outbox = outboxQuery.data;
  const diffs: ReconDiff[] = reconQuery.data?.items ?? [];
  const pendingDiffs = diffs.filter((item) => item.status !== 'RESOLVED').length;

  const outboxValue = (key: keyof NonNullable<typeof outbox>) =>
    outbox ? String(outbox[key]) : '—';

  return (
    <div className="admin-recon">
      <section className="section-card" aria-labelledby="outbox-title" data-testid="admin-outbox-stats">
        <div className="section-heading">
          <div><span className="section-kicker">OUTBOX</span><h2 id="outbox-title">资金事件 Outbox</h2>
            <p>状态在库里，排障不用猜 Broker 内部发生了什么。</p></div>
        </div>
        {outboxQuery.isLoading ? <LoadingSkeleton variant="rows" rows={2} label="正在加载统计…" /> : (
          <>
            <div className="profile-stats">
              <OutboxCard label="总事件" value={outboxValue('total')} />
              <OutboxCard label="待投递" value={outboxValue('pending')} hint="PENDING" />
              <OutboxCard label="已投递" value={outboxValue('sent')} />
              <OutboxCard label="DEAD" value={outboxValue('dead')} />
              <OutboxCard label="最老待投递" value={`${outboxValue('oldestPendingSeconds')} s`} />
            </div>
            <ul className="outbox-topics">
              {(outbox?.byTopic ?? []).map((topic) => (
                <li key={topic.topic} className="order-row">
                  <span>{topic.topic}</span>
                  <span className={topic.pending > 0 ? 'tag amber' : 'tag green'}>PENDING {topic.pending}</span>
                </li>
              ))}
            </ul>
          </>
        )}
      </section>

      <section className="section-card" aria-labelledby="recon-title" data-testid="admin-recon-table">
        <div className="section-heading">
          <div><span className="section-kicker">RECONCILIATION</span><h2 id="recon-title">对账差异</h2>
            <p>L1 借贷平衡 / L2 账户快照 / L3 托管闭环；差异非 0 即代表代码 bug。</p></div>
          <span className={pendingDiffs > 0 ? 'tag red' : 'tag green'}>{pendingDiffs} 条未解决</span>
        </div>
        {reconQuery.isLoading ? <LoadingSkeleton variant="table" rows={3} label="正在加载对账差异…" /> : diffs.length === 0 ? (
          <p className="muted">没有对账差异。</p>
        ) : (
          <div className="table-scroll">
            <table className="admin-table">
              <thead><tr><th>业务类型</th><th>业务号</th><th>账面</th><th>实际</th><th>差额</th><th>状态</th><th>发现时间</th></tr></thead>
              <tbody>
                {diffs.map((diff) => (
                  <tr key={diff.id} data-testid="admin-recon-row">
                    <td>{diff.bizType}</td>
                    <td>{diff.bizNo}</td>
                    <td>{formatCents(diff.expectedCents)}</td>
                    <td>{formatCents(diff.actualCents)}</td>
                    <td className={Number(diff.diffCents) === 0 ? '' : 'no'}>{formatCents(diff.diffCents)}</td>
                    <td><span className={statusTag(diff.status)}>{diff.status}</span></td>
                    <td>{new Date(diff.createdAt).toLocaleString('zh-CN')}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </section>
    </div>
  );
}
