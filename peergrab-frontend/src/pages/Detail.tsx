import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { useQueryClient } from '@tanstack/react-query';
import { api, STATUS_TEXT, BizError } from '../api';
import type { StatusChange } from '../api';
import {
  useDisputeQuery,
  useErrandDetailQuery,
  useErrandReviewsQuery,
  useTimelineQuery,
} from '../api/queries';
import { useEvidenceMutation, useReviewMutation, useUploadMutation } from '../api/mutations';
import { formatCents } from '../utils/money';
import { showToast } from '../utils/toast';
import LoadingSkeleton from '../components/LoadingSkeleton';
import ActionButtons from '../components/ActionButtons';
import QuotePanel from '../components/QuotePanel';
import ReviewDialog from '../components/ReviewDialog';
import { recoverPendingGrab } from '../grabRequests';

interface Props {
  errandId: string;
}

const ROLE_TEXT: Record<string, string> = {
  PUBLISHER: '发单人', CURRENT_RUNNER: '当前跑腿', ARBITRATOR: '仲裁员', VIEWER: '访客',
};
const TYPE_TEXT: Record<string, string> = {
  DELIVERY: '代取代送', BUY: '代买', QUEUE: '代排队', OTHER: '其他任务',
};
const STATUS_HINT: Record<string, string> = {
  DRAFT: '任务尚未公开，等待发布。',
  PUBLISHED: '任务已开放，正在等待跑腿接单。',
  LOCKED: '已有跑腿抢中任务，等待确认接单。',
  ACCEPTED: '跑腿已确认接单，等待取货。',
  PICKED_UP: '任务进行中，等待跑腿送达。',
  DELIVERED: '跑腿已送达，等待发单人确认完成。',
  SETTLED: '任务已完成，悬赏已结算。',
  CANCELLED: '任务已取消，悬赏将退回发单人。',
  DISPUTED: '任务正在仲裁，资金暂时保持托管。',
  REFUNDED: '任务已退款，悬赏已退回发单人。',
};
const ARBITRATE_RESULT_TEXT: Record<string, string> = {
  SETTLED_TO_RUNNER: '支持跑腿，资金已结算',
  REFUNDED_TO_PUBLISHER: '支持发单人，资金已退回',
};
const ARBITRATE_UNFINISHED_TEXT: Record<string, string> = {
  ALREADY_DONE: '该任务已被处理，本次仲裁未改动资金',
  CONFLICT: '任务状态已变化，请刷新后重试',
};

export default function Detail({ errandId }: Props) {
  const queryClient = useQueryClient();
  const detailQuery = useErrandDetailQuery(errandId);
  const timelineQuery = useTimelineQuery(errandId);
  const reviewsQuery = useErrandReviewsQuery(errandId);
  const card = detailQuery.data ?? null;
  const timeline: StatusChange[] = timelineQuery.data ?? [];
  const reviews = reviewsQuery.data ?? [];
  const canSeeDispute =
    !!card &&
    (card.status === 'DISPUTED' ||
      card.availableActions.includes('DISPUTE') ||
      card.availableActions.includes('ARBITRATE'));
  const disputeQuery = useDisputeQuery(errandId, canSeeDispute);
  const dispute = disputeQuery.data ?? null;

  const [arbitrating, setArbitrating] = useState(false);
  const [arbitrationBusy, setArbitrationBusy] = useState(false);
  const [reviewOpen, setReviewOpen] = useState(false);
  const [evidenceText, setEvidenceText] = useState('');
  const [evidenceFileUrl, setEvidenceFileUrl] = useState<string | null>(null);
  const [evidenceFileName, setEvidenceFileName] = useState<string | null>(null);

  const reviewMutation = useReviewMutation(errandId);
  const evidenceMutation = useEvidenceMutation(errandId);
  const uploadMutation = useUploadMutation();
  const grabRecoveryDone = useRef(false);

  const reload = useCallback(() => {
    void queryClient.invalidateQueries({ queryKey: ['errands'] });
    void queryClient.invalidateQueries({ queryKey: ['wallet'] });
  }, [queryClient]);

  useEffect(() => {
    setArbitrating(false);
    setReviewOpen(false);
    setEvidenceText('');
    setEvidenceFileUrl(null);
    setEvidenceFileName(null);
    grabRecoveryDone.current = false;
  }, [errandId]);

  // v2 抢单恢复：202/网络中断后重新进入详情页时，用持久化的同一 requestId 查询终态。
  useEffect(() => {
    if (!card || grabRecoveryDone.current) return;
    grabRecoveryDone.current = true;
    recoverPendingGrab(card.id, card.round)
      .then((outcome) => {
        if (!outcome) return;
        if (outcome.kind === 'success') {
          showToast('success', '上次抢单已成功，正在刷新任务状态。');
          reload();
        } else if (outcome.kind === 'failure') {
          showToast(outcome.retryable ? 'info' : 'error', `${outcome.message}（${outcome.code}）`);
          if (!outcome.retryable) reload();
        } else {
          showToast('info', outcome.message);
        }
      })
      .catch(() => {
        // 恢复失败不阻断详情加载。
      });
  }, [card, reload]);

  const arbitrate = async (favor: 'RUNNER' | 'PUBLISHER') => {
    setArbitrationBusy(true);
    try {
      const result = await api.arbitrate(errandId, favor);
      window.dispatchEvent(new Event('peergrab:wallet-changed'));
      const outcome = ARBITRATE_RESULT_TEXT[result.result];
      if (outcome) {
        showToast('success', `仲裁完成：${outcome}`);
        setArbitrating(false);
      } else {
        showToast('error', `仲裁未完成：${ARBITRATE_UNFINISHED_TEXT[result.result] || result.result || '未知结果'}`);
      }
      reload();
    } catch (error) {
      showToast('error', error instanceof BizError ? `${error.message}（${error.code}）` : '网络错误，请稍后重试。');
    } finally {
      setArbitrationBusy(false);
    }
  };

  const submitReview = async (payload: { rating: number; comment: string; tags: string[] }) => {
    try {
      await reviewMutation.mutateAsync(payload);
      showToast('success', '评价已提交，感谢你的反馈。');
      setReviewOpen(false);
    } catch (error) {
      showToast('error', error instanceof Error ? error.message : '评价提交失败');
    }
  };

  const uploadEvidence = async (file: File) => {
    try {
      const uploaded = await uploadMutation.mutateAsync(file);
      setEvidenceFileUrl(uploaded.url);
      setEvidenceFileName(uploaded.fileName);
      showToast('success', '证据文件已上传');
    } catch (error) {
      showToast('error', error instanceof Error ? error.message : '上传失败');
    }
  };

  const submitEvidence = async () => {
    if (!evidenceText.trim()) {
      showToast('error', '请填写证据说明');
      return;
    }
    try {
      await evidenceMutation.mutateAsync({
        description: evidenceText.trim(),
        fileUrl: evidenceFileUrl ?? undefined,
        fileName: evidenceFileName ?? undefined,
      });
      showToast('success', '证据已提交，等待仲裁员审核。');
      setEvidenceText('');
      setEvidenceFileUrl(null);
      setEvidenceFileName(null);
    } catch (error) {
      showToast('error', error instanceof Error ? error.message : '证据提交失败');
    }
  };

  const isParty = card?.role === 'PUBLISHER' || card?.role === 'CURRENT_RUNNER';
  const isTerminal = !!card && ['SETTLED', 'REFUNDED', 'CANCELLED'].includes(card.status);
  const canReview =
    !!card && isTerminal && card.hasReviewed === false &&
    (card.availableActions.includes('REVIEW') || isParty);
  const reviewActionCard = useMemo(() => {
    if (!card) return null;
    if (!canReview) return card;
    return card.availableActions.includes('REVIEW')
      ? card
      : { ...card, availableActions: [...card.availableActions, 'REVIEW'] };
  }, [card, canReview]);

  if (!card) {
    return detailQuery.isError ? (
      <div className="empty-state detail-empty" role="status">
        <h2>暂时无法打开任务</h2>
        <p>{detailQuery.error instanceof Error ? detailQuery.error.message : '网络错误'}</p>
        <button type="button" className="btn btn-secondary" onClick={() => void detailQuery.refetch()}>重试</button>
      </div>
    ) : (
      <div className="detail-page" data-testid="detail-page">
        <LoadingSkeleton variant="panel" rows={1} label="正在加载任务详情…" />
      </div>
    );
  }

  const targetName = card.role === 'CURRENT_RUNNER' ? '发单人' : '跑腿伙伴';

  return (
    <div className="detail-page" data-testid="detail-page">
      <a className="detail-back" href="#/square">← 返回任务广场</a>
      <header className="page-intro detail-intro">
        <div className="page-intro__copy">
          <span className="page-eyebrow">TASK DETAILS · #{String(card.id).slice(-8)}</span>
          <h1>{card.title}</h1>
          <p>{STATUS_HINT[card.status] ?? '查看这条任务的最新进度与可执行操作。'}</p>
        </div>
        <span className={`status status-${card.status}`}>{STATUS_TEXT[card.status] ?? card.status}</span>
      </header>

      {detailQuery.isError && <div className="banner warn" role="alert">更新任务失败</div>}

      <section className="detail-summary" aria-label="任务概览">
        <div className="detail-summary__reward">
          <span>悬赏报酬</span>
          <strong className="reward">{formatCents(card.rewardCents)}</strong>
          <small>发布时已托管</small>
        </div>
        <div className="detail-summary__item">
          <span>任务类型</span>
          <strong>{TYPE_TEXT[card.type] ?? card.type}</strong>
        </div>
        <div className="detail-summary__item">
          <span>接单名额</span>
          <strong>{card.slotTaken} / {card.slotTotal}</strong>
          <small>已接 / 总名额</small>
        </div>
        <div className="detail-summary__item">
          <span>当前身份</span>
          <strong>{ROLE_TEXT[card.role] ?? card.role}</strong>
        </div>
      </section>

      <div className="detail-grid">
        <div className="detail-main">
          <section className="section-card detail-actions" aria-labelledby="detail-actions-title">
            <div className="section-heading">
              <div>
                <span className="section-heading__eyebrow">NEXT STEP</span>
                <h2 id="detail-actions-title">下一步操作</h2>
                <p>页面会根据任务进度和你的身份显示可用操作。</p>
              </div>
            </div>
            {reviewActionCard && reviewActionCard.availableActions.length > 0
              ? (
                <ActionButtons
                  card={reviewActionCard}
                  onChanged={reload}
                  onRequestArbitration={() => setArbitrating(true)}
                  onRequestReview={() => setReviewOpen(true)}
                />
              )
              : <p className="detail-actions__idle">当前无需你操作；有新进度时，这里会显示下一步。</p>}

            {arbitrating && card.availableActions.includes('ARBITRATE') && (
              <div className="arbitrate-zone">
                <div className="arbitrate-zone__heading">
                  <strong>选择仲裁结果</strong>
                  <button type="button" className="link-btn" onClick={() => setArbitrating(false)} disabled={arbitrationBusy}>返回</button>
                </div>
                <p>请核对事实后选择托管资金去向。提交后将完成本次仲裁。</p>
                <div className="arbitrate-choose">
                  <button type="button" className="btn btn-deliver" disabled={arbitrationBusy}
                    onClick={() => void arbitrate('RUNNER')}>支持跑腿 · 结算悬赏</button>
                  <button type="button" className="btn btn-cancel" disabled={arbitrationBusy}
                    onClick={() => void arbitrate('PUBLISHER')}>支持发单人 · 全额退款</button>
                </div>
              </div>
            )}
          </section>

          <section className="section-card detail-facts" aria-labelledby="detail-facts-title">
            <div className="section-heading">
              <div><span className="section-heading__eyebrow">INFORMATION</span><h2 id="detail-facts-title">任务信息</h2></div>
            </div>
            <dl className="detail-facts__list">
              <div><dt>任务编号</dt><dd>#{card.id}</dd></div>
              <div><dt>发单人</dt><dd><a href={`#/users/${card.publisherId}`}>#{String(card.publisherId).slice(-6)}</a></dd></div>
              <div><dt>当前跑腿</dt><dd>{card.grabberId && card.grabberId !== '-1'
                ? <a href={`#/users/${card.grabberId}`}>#{String(card.grabberId).slice(-6)}</a> : '等待接单'}</dd></div>
              <div><dt>取件地点</dt><dd>{card.pickupBuilding ? `${card.pickupBuilding.name} · ${card.pickupFloor ?? 1} 层` : '—'}</dd></div>
              <div><dt>送达地点</dt><dd>{card.deliveryBuilding ? `${card.deliveryBuilding.name} · ${card.deliveryFloor ?? 1} 层` : '—'}</dd></div>
              <div><dt>路线距离</dt><dd>{card.distanceText ?? (card.distanceMeters ? `${card.distanceMeters} 米` : '—')}</dd></div>
              <div><dt>流转轮次</dt><dd>第 {card.round + 1} 轮</dd></div>
            </dl>
            {card.quote && (
              <div className="detail-quote">
                <QuotePanel quote={card.quote} compact />
              </div>
            )}
          </section>

          {dispute && (
            <section className="section-card dispute-panel" aria-labelledby="dispute-title" data-testid="dispute-panel">
              <div className="section-heading">
                <div>
                  <span className="section-heading__eyebrow">DISPUTE</span>
                  <h2 id="dispute-title">争议与证据</h2>
                  <p>争议期间托管资金保持冻结，由仲裁员根据双方证据裁决。</p>
                </div>
                <span className={dispute.status === 'OPEN' ? 'tag amber' : 'tag green'}>
                  {dispute.status === 'OPEN' ? '待仲裁' : '已裁决'}
                </span>
              </div>
              <p className="muted">发起原因：{dispute.reason || '未填写'}</p>
              <ul className="evidence-list">
                {dispute.evidence.map((item) => (
                  <li key={item.id} className="evidence-item">
                    <strong>{item.uploaderId === String(card.publisherId) ? '发单人' : '跑腿'}</strong>
                    <p>{item.description}</p>
                    {item.fileUrl && <a href={item.fileUrl} target="_blank" rel="noreferrer">{item.fileName ?? '查看附件'}</a>}
                    <time dateTime={item.createdAt}>{new Date(item.createdAt).toLocaleString('zh-CN')}</time>
                  </li>
                ))}
                {dispute.evidence.length === 0 && <li className="muted">暂无证据。</li>}
              </ul>
              {dispute.status === 'OPEN' && isParty && (
                <div className="evidence-form" data-testid="dispute-evidence-form">
                  <label htmlFor="evidence-desc">补充证据说明</label>
                  <textarea id="evidence-desc" data-testid="dispute-evidence-text" rows={3} maxLength={300}
                    value={evidenceText} onChange={(event) => setEvidenceText(event.target.value)}
                    placeholder="例如：约定地点无人、沟通记录、送达凭证说明…" />
                  <div className="evidence-form__actions">
                    <label className="btn btn-secondary upload-btn">
                      {uploadMutation.isPending ? '上传中…' : (evidenceFileName ?? '上传附件')}
                      <input type="file" accept="image/*,.pdf" hidden
                        data-testid="dispute-evidence-file"
                        onChange={(event) => {
                          const file = event.target.files?.[0];
                          if (file) void uploadEvidence(file);
                        }} />
                    </label>
                    <button type="button" className="btn btn-primary" data-testid="dispute-evidence-submit"
                      disabled={evidenceMutation.isPending}
                      onClick={() => void submitEvidence()}>
                      {evidenceMutation.isPending ? '提交中…' : '提交证据'}
                    </button>
                  </div>
                </div>
              )}
              {dispute.status === 'DECIDED' && (
                <p className="banner info">
                  裁决结果：{dispute.favor === 'RUNNER' ? '支持跑腿' : dispute.favor === 'PUBLISHER' ? '支持发单人' : '分摊'}
                  {dispute.reasonOfDecision ? ` · ${dispute.reasonOfDecision}` : ''}
                </p>
              )}
            </section>
          )}

          <section className="section-card review-panel" aria-labelledby="review-title" data-testid="review-panel">
            <div className="section-heading">
              <div>
                <span className="section-heading__eyebrow">REVIEWS</span>
                <h2 id="review-title">交易评价</h2>
                <p>任务进入终态后，双方可以互相评价；评价会影响信用与排序。</p>
              </div>
              {canReview && (
                <button type="button" className="btn btn-secondary" data-testid="open-review"
                  onClick={() => setReviewOpen(true)}>
                  {card.hasReviewed ? '已评价' : '评价本次交易'}
                </button>
              )}
            </div>
            {reviews.length === 0 ? (
              <p className="muted">还没有评价。</p>
            ) : (
              <ul className="review-list">
                {reviews.map((review) => (
                  <li key={review.id} className="review-item">
                    <div className="review-item__head">
                      <strong>{review.fromDisplayName ?? `用户 #${String(review.fromUserId).slice(-6)}`}</strong>
                      <span className="review-stars-static">{'★'.repeat(review.rating)}{'☆'.repeat(5 - review.rating)}</span>
                      <time dateTime={review.createdAt}>{new Date(review.createdAt).toLocaleDateString('zh-CN')}</time>
                    </div>
                    <p>{review.comment}</p>
                    {review.tags.length > 0 && (
                      <div className="review-tags">{review.tags.map((tag) => <span key={tag} className="tag-chip">{tag}</span>)}</div>
                    )}
                  </li>
                ))}
              </ul>
            )}
          </section>
        </div>

        <aside className="section-card detail-timeline" aria-labelledby="detail-timeline-title">
          <div className="section-heading">
            <div><span className="section-heading__eyebrow">ACTIVITY</span><h2 id="detail-timeline-title">任务进度</h2>
              <p>每一步状态变化都会记录在这里。</p></div>
          </div>
          {timelineQuery.isError && (
            <div className="banner warn" role="alert">
              进度加载失败{" "}
              <button type="button" className="link-btn" onClick={() => void timelineQuery.refetch()}>重试</button>
            </div>
          )}
          {timeline.length === 0 ? <p className="detail-timeline__empty">暂无进度记录。</p> : (
            <ol className="detail-timeline__list">
              {timeline.map((change, index) => (
                <li key={`${change.time}-${index}`} className="detail-timeline__item">
                  <span className="detail-timeline__marker" aria-hidden="true" />
                  <div className="detail-timeline__content">
                    <strong>{STATUS_TEXT[change.to] ?? change.to}</strong>
                    <p>{STATUS_TEXT[change.from] ?? change.from} → {STATUS_TEXT[change.to] ?? change.to}</p>
                    <div className="detail-timeline__meta">
                      <time dateTime={change.time}>{new Date(change.time).toLocaleString('zh-CN', { month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit' })}</time>
                      <span>{change.operatorId === '-1' ? '系统更新' : `用户 #${String(change.operatorId).slice(-6)}`}</span>
                      {change.round > 0 && <span>第 {change.round + 1} 轮</span>}
                    </div>
                  </div>
                </li>
              ))}
            </ol>
          )}
          <p className="detail-timeline__hint">抢单后若未及时确认，系统会自动释放名额并重新开放任务。</p>
        </aside>
      </div>

      <ReviewDialog
        open={reviewOpen}
        targetName={targetName}
        busy={reviewMutation.isPending}
        onClose={() => setReviewOpen(false)}
        onSubmit={(payload) => void submitReview(payload)}
      />
    </div>
  );
}
