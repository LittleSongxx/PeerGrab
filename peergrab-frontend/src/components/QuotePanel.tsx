import type { Cents } from '../utils/money';
import { formatCents } from '../utils/money';
import type { ErrandQuote } from '../api/types';

interface Props {
  quote: ErrandQuote | null | undefined;
  loading?: boolean;
  compact?: boolean;
}

/** 费用拆解：悬赏 + 取送/楼层/距离服务费 = 合计；数据全部来自 /api/errands/quote。 */
export default function QuotePanel({ quote, loading, compact }: Props) {
  if (!quote) {
    return (
      <div className={compact ? 'quote-panel quote-panel--compact' : 'quote-panel'} data-testid="quote-panel">
        <p className="muted">{loading ? '正在计算费用…' : '选择取件/送达楼栋后显示费用明细。'}</p>
      </div>
    );
  }
  return (
    <div className={compact ? 'quote-panel quote-panel--compact' : 'quote-panel'} data-testid="quote-panel">
      <div className="quote-panel__head">
        <strong>费用明细</strong>
        <span className="tag blue">距离 {quote.distanceText}</span>
      </div>
      <div className="quote-panel__rows">
        <div className="quote-row">
          <span>悬赏金额</span>
          <span>{formatCents(quote.rewardCents as Cents)}</span>
        </div>
        {(quote.lines ?? []).map((line) => (
          <div className="quote-row" key={line.label}>
            <span>{line.label}</span>
            <span>{formatCents(line.amountCents as Cents)}</span>
          </div>
        ))}
        <div className="quote-row">
          <span>平台服务费</span>
          <span>{formatCents((quote.platformFeeCents ?? 0) as Cents)}</span>
        </div>
        <div className="quote-row quote-row--total">
          <span>合计</span>
          <strong>{formatCents(quote.totalCents as Cents)}</strong>
        </div>
        <div className="quote-row quote-row--hint">
          <span>跑腿实得（扣除 {formatCents(quote.commissionCents as Cents)} 佣金）</span>
          <span>{formatCents((Number(quote.rewardCents) - Number(quote.commissionCents)) as Cents)}</span>
        </div>
      </div>
    </div>
  );
}
