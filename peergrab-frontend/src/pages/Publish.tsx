import { useEffect, useMemo, useState } from 'react';
import type { FormEvent } from 'react';
import { useNavigate } from 'react-router-dom';
import { getUserId } from '../api';
import { useAuth } from '../auth/AuthProvider';
import { useBuildingsQuery, useQuoteQuery } from '../api/queries';
import { usePublishMutation } from '../api/mutations';
import { formatCents, parseYuanToCents } from '../utils/money';
import { showToast } from '../utils/toast';
import { newRequestId } from '../utils/requestId';
import QuotePanel from '../components/QuotePanel';

const PENDING_PUBLISH_KEY = 'peergrab_pending_publish';

const TYPE_TEXT: Record<string, string> = {
  DELIVERY: '跑腿配送', BUY: '代购', QUEUE: '代排队', OTHER: '其他',
};

/** Reuse the same key if a response was lost, including after a page reload. */
function requestIdFor(payload: object): string {
  const fingerprint = JSON.stringify({ userId: getUserId(), payload });
  try {
    const stored = JSON.parse(sessionStorage.getItem(PENDING_PUBLISH_KEY) || 'null') as
      | { fingerprint?: string; requestId?: string }
      | null;
    if (stored?.fingerprint === fingerprint && stored.requestId) return stored.requestId;
  } catch {
    // Malformed browser storage cannot stop publication.
  }
  const requestId = newRequestId();
  try {
    sessionStorage.setItem(PENDING_PUBLISH_KEY, JSON.stringify({ fingerprint, requestId }));
  } catch {
    /* The current request still has its idempotency key. */
  }
  return requestId;
}

export default function Publish() {
  const { roles } = useAuth();
  const navigate = useNavigate();
  const isArbitrator = roles.includes('ARBITRATOR');

  const [title, setTitle] = useState('');
  const [reward, setReward] = useState('15');
  const [type, setType] = useState('DELIVERY');
  const [pickupBuildingId, setPickupBuildingId] = useState('');
  const [deliveryBuildingId, setDeliveryBuildingId] = useState('');
  const [pickupFloor, setPickupFloor] = useState(1);
  const [deliveryFloor, setDeliveryFloor] = useState(1);
  const [result, setResult] = useState<{ kind: 'success' | 'error'; text: string; id?: string } | null>(null);

  const buildingsQuery = useBuildingsQuery(1);
  const publishMutation = usePublishMutation();

  useEffect(() => {
    const buildings = buildingsQuery.data ?? [];
    if (buildings.length === 0) return;
    setPickupBuildingId((current) => current || buildings[0].id);
    setDeliveryBuildingId((current) => current || buildings[Math.min(1, buildings.length - 1)].id);
  }, [buildingsQuery.data]);

  const parsedReward = parseYuanToCents(reward);
  const rewardCents = parsedReward.cents;
  const rewardError = parsedReward.error;

  const quoteDraft = useMemo(() => {
    if (!pickupBuildingId || !deliveryBuildingId) return null;
    return {
      rewardCents,
      pickupBuildingId,
      deliveryBuildingId,
      pickupFloor,
      deliveryFloor,
      type,
    };
  }, [rewardCents, pickupBuildingId, deliveryBuildingId, pickupFloor, deliveryFloor, type]);
  const quoteQuery = useQuoteQuery(quoteDraft);
  const quote = quoteQuery.data ?? null;
  // 有楼栋时服务端报价是权威金额；输入框仅作为无楼栋 legacy 路径的兜底。
  const effectiveCents = quote?.totalCents ?? rewardCents;

  const submit = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (publishMutation.isPending || isArbitrator) return;
    setResult(null);
    try {
      if (!title.trim()) throw new Error('请填写任务标题');
      if (title.trim().length > 64) throw new Error('任务标题最多 64 个字');
      if (rewardError) throw new Error(rewardError);
      const pickupId = pickupBuildingId || buildingsQuery.data?.[0]?.id || 'b-library';
      const deliveryId = deliveryBuildingId || buildingsQuery.data?.[1]?.id || buildingsQuery.data?.[0]?.id || 'b-dorm6';
      if (!pickupId || !deliveryId) throw new Error('请选择取件与送达楼栋');
      const payload = {
        title: title.trim(),
        rewardCents,
        slotTotal: 1,
        type,
        pickupBuildingId,
        deliveryBuildingId,
        pickupFloor,
        deliveryFloor,
      };
      const response = await publishMutation.mutateAsync({
        draft: payload,
        requestId: requestIdFor(payload),
      });
      try {
        sessionStorage.removeItem(PENDING_PUBLISH_KEY);
      } catch {
        /* Browser storage is optional. */
      }
      setResult({
        kind: 'success',
        text: `发布成功，${formatCents(response.frozenCents)} 已托管，等待跑腿接单。`,
        id: String(response.errandId),
      });
      showToast('success', '任务已发布并完成资金托管');
      setTitle('');
    } catch (cause) {
      setResult({
        kind: 'error',
        text: cause instanceof Error ? cause.message : '发布失败，请稍后重试',
      });
    }
  };

  return (
    <div className="publish-page page-stack" data-testid="publish-page">
      <header className="page-intro">
        <div>
          <span className="page-eyebrow">发起校园互助</span>
          <h1>发布任务</h1>
          <p>说明你的需求、设置悬赏与取送楼栋，系统会实时给出费用明细。</p>
        </div>
        <button type="button" className="btn btn-secondary page-intro-action" onClick={() => navigate('/mine')}>
          查看我的任务
        </button>
      </header>

      <div className="publish-layout">
        <form className="section-card publish-form" onSubmit={(event) => void submit(event)}>
          {isArbitrator && (
            <div className="banner warn" role="alert">
              当前为仲裁员身份，仲裁员不参与发布任务。如需发布，请切换为普通用户身份。
            </div>
          )}
          <div className="section-heading">
            <div>
              <span className="section-kicker">任务信息</span>
              <h2>填写任务详情</h2>
              <p>取送楼栋与楼层会影响跑腿距离和服务费，发布前可在右侧核对。</p>
            </div>
          </div>

          <div className="publish-fields">
            <div className="publish-field">
              <label htmlFor="publish-title">任务标题 <span className="required-mark">*</span></label>
              <input id="publish-title" value={title} maxLength={64} required
                     onChange={(event) => { setTitle(event.target.value); setResult(null); }}
                     placeholder="例如：帮我从三食堂带一份饭到 6 号楼" />
              <div className="publish-field-meta"><span>一句话说明要做什么</span><span>{title.length}/64</span></div>
            </div>

            <div className="publish-field">
              <label htmlFor="publish-type">任务类型 <span className="required-mark">*</span></label>
              <select id="publish-type" value={type} onChange={(event) => { setType(event.target.value); setResult(null); }}>
                <option value="DELIVERY">跑腿配送</option>
                <option value="BUY">代购</option>
                <option value="QUEUE">代排队</option>
                <option value="OTHER">其他</option>
              </select>
              <span className="publish-field-hint">选择最贴近任务内容的类型</span>
            </div>

            <div className="publish-field">
              <label htmlFor="publish-reward">悬赏金额 <span className="required-mark">*</span></label>
              <div className="publish-money-input">
                <span aria-hidden="true">¥</span>
                <input id="publish-reward" type="text" inputMode="decimal" autoComplete="off"
                       data-testid="publish-reward"
                       value={reward} required onChange={(event) => { setReward(event.target.value); setResult(null); }} />
                <span>元</span>
              </div>
              {rewardError
                ? <span className="publish-field-hint is-error" role="alert">{rewardError}</span>
                : <span className="publish-field-hint">{quote
                    ? `有楼栋时以服务端报价为准，实际托管 ${formatCents(effectiveCents)}`
                    : '发布时从可用余额托管，完成后结算给跑腿'}</span>}
            </div>

            <div className="publish-field">
              <label htmlFor="publish-pickup-building">取件楼栋 <span className="required-mark">*</span></label>
              <select id="publish-pickup-building" data-testid="publish-pickup-building"
                value={pickupBuildingId} onChange={(event) => setPickupBuildingId(event.target.value)}>
                {(buildingsQuery.data ?? []).map((building) => (
                  <option key={building.id} value={building.id}>{building.name}</option>
                ))}
              </select>
              <div className="publish-field-meta">
                <span>取件楼层</span>
                <input type="number" min={1} max={30} value={pickupFloor} aria-label="取件楼层"
                  data-testid="publish-pickup-floor"
                  onChange={(event) => setPickupFloor(Math.max(1, Number(event.target.value) || 1))} />
              </div>
            </div>

            <div className="publish-field">
              <label htmlFor="publish-delivery-building">送达楼栋 <span className="required-mark">*</span></label>
              <select id="publish-delivery-building" data-testid="publish-delivery-building"
                value={deliveryBuildingId} onChange={(event) => setDeliveryBuildingId(event.target.value)}>
                {(buildingsQuery.data ?? []).map((building) => (
                  <option key={building.id} value={building.id}>{building.name}</option>
                ))}
              </select>
              <div className="publish-field-meta">
                <span>送达楼层</span>
                <input type="number" min={1} max={30} value={deliveryFloor} aria-label="送达楼层"
                  data-testid="publish-delivery-floor"
                  onChange={(event) => setDeliveryFloor(Math.max(1, Number(event.target.value) || 1))} />
              </div>
            </div>
          </div>

          {result && (
            <div className={result.kind === 'success' ? 'banner info publish-result' : 'banner warn publish-result'} role="status">
              <strong>{result.kind === 'success' ? '发布成功' : '发布失败'}</strong>
              <span>{result.text}</span>
              {result.id && <a href={`#/detail/${result.id}`}>查看任务详情 ↗</a>}
            </div>
          )}

          <div className="publish-form-footer">
            <p>点击发布即确认将悬赏金额用于任务托管。</p>
            <button className="btn btn-primary publish-submit" type="submit" data-testid="publish-submit"
                    disabled={publishMutation.isPending || isArbitrator || Boolean(rewardError)}>
              {publishMutation.isPending ? '发布中…' : '发布并托管'} <span aria-hidden="true">↗</span>
            </button>
          </div>
        </form>

        <aside className="publish-sidebar">
          <div className="section-card publish-summary">
            <span className="section-kicker">发布预览</span>
            <h2>本次悬赏</h2>
            <strong className="publish-summary-amount">{formatCents(effectiveCents)}</strong>
            <div className="publish-summary-row"><span>任务类型</span><strong>{TYPE_TEXT[type]}</strong></div>
            <div className="publish-summary-row"><span>接单名额</span><strong>1 人</strong></div>
            <QuotePanel quote={quote} loading={quoteQuery.isFetching} />
            <p>发布后，同学可以在任务广场看到并抢接任务。</p>
          </div>
          <div className="section-card publish-steps">
            <span className="section-kicker">接下来会发生什么</span>
            <ol>
              <li><span>01</span><div><strong>发布并托管</strong><p>悬赏从钱包余额扣除，交由平台托管。</p></div></li>
              <li><span>02</span><div><strong>同学接单</strong><p>确认接单后，跑腿开始执行任务。</p></div></li>
              <li><span>03</span><div><strong>完成并结算</strong><p>送达后由你确认完成，悬赏结算给跑腿。</p></div></li>
            </ol>
          </div>
        </aside>
      </div>
    </div>
  );
}
