import { useState } from 'react';

const RATING_TEXT = ['很差', '较差', '一般', '满意', '非常满意'];
const TAGS = ['准时', '沟通顺畅', '认真负责', '态度友好'];

interface Props {
  open: boolean;
  targetName: string;
  busy?: boolean;
  onClose: () => void;
  onSubmit: (payload: { rating: number; comment: string; tags: string[] }) => void;
}

/** 评价弹窗：1–5 星 + 标签 + 文字；提交后由父组件失效详情与评价列表。 */
export default function ReviewDialog({ open, targetName, busy, onClose, onSubmit }: Props) {
  const [rating, setRating] = useState(5);
  const [comment, setComment] = useState('');
  const [tags, setTags] = useState<string[]>([]);

  if (!open) return null;

  const toggleTag = (tag: string) => {
    setTags((current) => (current.includes(tag) ? current.filter((item) => item !== tag) : [...current, tag]));
  };

  return (
    <div className="modal-backdrop" role="presentation" onClick={onClose}>
      <div
        className="modal-card"
        role="dialog"
        aria-modal="true"
        aria-label="评价本次交易"
        data-testid="review-dialog"
        onClick={(event) => event.stopPropagation()}
      >
        <div className="modal-head">
          <strong>评价 {targetName}</strong>
          <button type="button" className="link-btn" onClick={onClose}>关闭</button>
        </div>
        <p className="muted">真实评价会进入对方主页，并影响信用与排序。</p>
        <div className="review-stars" role="radiogroup" aria-label="评分">
          {[1, 2, 3, 4, 5].map((value) => (
            <button
              key={value}
              type="button"
              role="radio"
              aria-checked={rating === value}
              aria-label={`${value} 星`}
              data-testid={`review-star-${value}`}
              className={value <= rating ? 'star-btn is-active' : 'star-btn'}
              onClick={() => setRating(value)}
            >
              ★
            </button>
          ))}
          <span className="muted">{RATING_TEXT[rating - 1]}</span>
        </div>
        <div className="review-tags">
          {TAGS.map((tag) => (
            <button
              key={tag}
              type="button"
              className={tags.includes(tag) ? 'tag-chip active' : 'tag-chip'}
              onClick={() => toggleTag(tag)}
            >
              {tag}
            </button>
          ))}
        </div>
        <textarea
          className="review-comment"
          data-testid="review-comment"
          aria-label="评价内容"
          rows={4}
          maxLength={200}
          placeholder="说说这次合作的体验（最多 200 字）"
          value={comment}
          onChange={(event) => setComment(event.target.value)}
        />
        <div className="modal-actions">
          <button type="button" className="btn btn-secondary" onClick={onClose} disabled={busy}>稍后再说</button>
          <button
            type="button"
            className="btn btn-primary"
            data-testid="review-submit"
            disabled={busy || comment.trim().length === 0}
            onClick={() => onSubmit({ rating, comment: comment.trim(), tags })}
          >
            {busy ? '提交中…' : '提交评价'}
          </button>
        </div>
      </div>
    </div>
  );
}
