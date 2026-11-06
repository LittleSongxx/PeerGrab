import { useProfileQuery, useUserReviewsQuery } from '../api/queries';
import { useAuth } from '../auth/AuthProvider';
import LoadingSkeleton from '../components/LoadingSkeleton';
import UiIcon from '../components/UiIcon';

interface Props {
  userId: string;
}

const ROLE_LABEL: Record<string, string> = {
  USER: '普通用户', ARBITRATOR: '仲裁员', ADMIN: '管理员',
};

/** 公开主页：信用、成交、评分与收到的评价列表。 */
export default function UserProfile({ userId }: Props) {
  const { userId: selfId } = useAuth();
  const profileQuery = useProfileQuery(userId);
  const reviewsQuery = useUserReviewsQuery(userId);
  const profile = profileQuery.data;
  const reviews = reviewsQuery.data ?? [];
  const isSelf = selfId !== null && String(selfId) === String(userId);

  if (profileQuery.isLoading) {
    return (
      <div className="page-stack" data-testid="profile-page">
        <LoadingSkeleton variant="panel" rows={1} label="正在加载用户主页…" />
      </div>
    );
  }

  if (profileQuery.isError || !profile) {
    return (
      <div className="empty-state" data-testid="profile-page">
        <h2>用户不存在或已注销</h2>
        <p>{profileQuery.error instanceof Error ? profileQuery.error.message : '请稍后重试'}</p>
        <a className="btn btn-secondary" href="#/square">返回任务广场</a>
      </div>
    );
  }

  return (
    <div className="page-stack profile-page" data-testid="profile-page">
      <header className="page-intro">
        <div>
          <span className="page-eyebrow">PUBLIC PROFILE · #{String(profile.userId).slice(-6)}</span>
          <h1>{profile.displayName}{isSelf ? '（我）' : ''}</h1>
          <p>
            {profile.verifiedStudent ? '已认证学生 · ' : ''}
            {profile.roles.map((role) => ROLE_LABEL[role] ?? role).join(' / ')}
          </p>
        </div>
        <span className="profile-avatar profile-avatar--large">{profile.displayName.slice(0, 1)}</span>
      </header>

      <section className="profile-stats">
        <div className="metric-card"><span>信用分</span><strong>{profile.creditScore}</strong></div>
        <div className="metric-card"><span>平均评分</span><strong>{profile.ratingAvg.toFixed(1)} ★</strong></div>
        <div className="metric-card"><span>已完成任务</span><strong>{profile.completedCount}</strong></div>
        <div className="metric-card"><span>收到评价</span><strong>{profile.reviewCount}</strong></div>
      </section>

      <section className="section-card" aria-labelledby="profile-reviews-title">
        <div className="section-heading">
          <div>
            <span className="section-kicker">REVIEWS</span>
            <h2 id="profile-reviews-title">收到的评价</h2>
            <p>评价来自真实完成的交易，会长期展示在主页。</p>
          </div>
          <span className="tag blue"><UiIcon name="award" size={14} /> {reviews.length} 条</span>
        </div>
        {reviewsQuery.isLoading ? (
          <LoadingSkeleton variant="rows" rows={3} label="正在加载评价…" />
        ) : reviews.length === 0 ? (
          <p className="muted">还没有收到评价。</p>
        ) : (
          <ul className="review-list">
            {reviews.map((review) => (
              <li key={review.id} className="review-item">
                <div className="review-item__head">
                  <strong>{review.fromDisplayName ?? `用户 #${String(review.fromUserId).slice(-6)}`}</strong>
                  <span className="review-stars-static">{'★'.repeat(review.rating)}{'☆'.repeat(5 - review.rating)}</span>
                  <time dateTime={review.createdAt}>{new Date(review.createdAt).toLocaleDateString('zh-CN')}</time>
                </div>
                {review.errandTitle && <p className="muted">任务：{review.errandTitle}</p>}
                <p>{review.comment}</p>
                {review.tags.length > 0 && (
                  <div className="review-tags">
                    {review.tags.map((tag) => <span key={tag} className="tag-chip">{tag}</span>)}
                  </div>
                )}
              </li>
            ))}
          </ul>
        )}
      </section>

      <section className="section-card">
        <div className="section-heading">
          <div><span className="section-kicker">INFO</span><h2>帐号信息</h2></div>
        </div>
        <dl className="detail-facts__list">
          <div><dt>用户编号</dt><dd>#{profile.userId}</dd></div>
          <div><dt>账号</dt><dd>{profile.username}</dd></div>
          <div><dt>校区</dt><dd>校区 {profile.campusId}</dd></div>
          <div><dt>加入时间</dt><dd>{new Date(profile.joinedAt).toLocaleDateString('zh-CN')}</dd></div>
          <div><dt>学生认证</dt><dd>{profile.verifiedStudent ? '已认证' : '未认证'}</dd></div>
        </dl>
      </section>
    </div>
  );
}
