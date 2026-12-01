// 带类型的 API 客户端：统一 Result<T> / 401 刷新复用 api.ts 的底层 request，
// 这里只负责「路径 + 入参 + 出参类型」。所有页面/查询/变更都从这里走。
import { BizError, getToken, request } from '../api';
import type { ErrandCard, StatusChange } from '../api';
import type {
  AuthSession,
  CampusBuilding,
  Dispute,
  DisputeEvidence,
  ErrandQuote,
  Paged,
  PageQuery,
  PublishDraft,
  QuoteDraft,
  ReconDiff,
  RegisterPayload,
  Review,
  StudentVerification,
  UploadedFile,
  UserProfile,
  WalletOrder,
  OutboxStats,
} from './types';

// ---------------------------------------------------------------------------
// auth / users
// ---------------------------------------------------------------------------
export const authApi = {
  login(payload: { userId?: number; username?: string; password: string }) {
    return request<AuthSession>('/api/auth/login', 'POST', payload);
  },
  register(payload: RegisterPayload) {
    return request<AuthSession>('/api/auth/register', 'POST', payload);
  },
  me() {
    return request<UserProfile>('/api/users/me');
  },
};

export const usersApi = {
  get(userId: string) {
    return request<UserProfile>(`/api/users/${encodeURIComponent(userId)}`);
  },
  reviews(userId: string) {
    return request<Review[]>(`/api/users/${encodeURIComponent(userId)}/reviews`);
  },
};

// ---------------------------------------------------------------------------
// campus / errands
// ---------------------------------------------------------------------------
export const campusApi = {
  buildings(campusId = 1) {
    return request<CampusBuilding[]>(`/api/campus/${campusId}/buildings`);
  },
};

export interface ErrandListQuery extends PageQuery {
  campusId?: number;
}

export const errandsApi = {
  list(query: ErrandListQuery = {}) {
    const params = new URLSearchParams();
    params.set('campusId', String(query.campusId ?? 1));
    params.set('cursor', query.cursor ?? '');
    params.set('size', String(query.size ?? 20));
    if (query.status) params.set('status', query.status);
    return request<{ items: ErrandCard[]; nextCursor: string }>(`/api/errands?${params.toString()}`);
  },
  mine(role: 'PUBLISHED_BY_ME' | 'GRABBED_BY_ME', page = 0, size = 20) {
    return request<ErrandCard[]>(`/api/errands/mine?role=${role}&page=${page}&size=${size}`);
  },
  detail(id: string) {
    return request<ErrandCard>(`/api/errands/${encodeURIComponent(id)}`);
  },
  timeline(id: string) {
    return request<StatusChange[]>(`/api/errands/${encodeURIComponent(id)}/timeline`);
  },
  quote(draft: QuoteDraft) {
    return request<ErrandQuote>('/api/errands/quote', 'POST', draft);
  },
  publish(draft: PublishDraft, requestId: string) {
    return request<{ errandId: string; status: string; frozenCents: number | string }>('/api/errands', 'POST', draft, {
      'X-Request-Id': requestId,
    });
  },
  action(
    id: string,
    name: 'confirm' | 'pickup' | 'deliver' | 'settle' | 'cancel' | 'dispute' | 'grab',
  ) {
    return request<{ result?: string } | null>(`/api/errands/${encodeURIComponent(id)}/${name}`, 'POST');
  },
  reviews(id: string) {
    return request<Review[]>(`/api/errands/${encodeURIComponent(id)}/reviews`);
  },
  createReview(id: string, payload: { rating: number; comment: string; tags: string[] }) {
    return request<Review>(`/api/errands/${encodeURIComponent(id)}/reviews`, 'POST', payload);
  },
  dispute(id: string) {
    return request<Dispute | null>(`/api/errands/${encodeURIComponent(id)}/dispute`);
  },
  addEvidence(id: string, payload: { description: string; fileUrl?: string; fileName?: string }) {
    return request<DisputeEvidence>(
      `/api/errands/${encodeURIComponent(id)}/dispute/evidence`,
      'POST',
      payload,
    );
  },
};

// ---------------------------------------------------------------------------
// wallet
// ---------------------------------------------------------------------------
export interface WalletSummary {
  availableCents: number | string;
  frozenCents: number | string;
}

export const walletApi = {
  summary() {
    return request<WalletSummary>('/api/wallet');
  },
  ledger(cursor = '', size = 20) {
    return request<{ items: import('../api').LedgerEntry[]; nextCursor: string }>(
      `/api/wallet/ledger?cursor=${encodeURIComponent(cursor)}&size=${size}`,
    );
  },
  recharges() {
    return request<WalletOrder[]>('/api/wallet/recharges');
  },
  recharge(payload: { amountCents: number; requestId: string }) {
    return request<WalletOrder>('/api/wallet/recharges', 'POST', payload);
  },
  withdrawals() {
    return request<WalletOrder[]>('/api/wallet/withdrawals');
  },
  withdraw(payload: { amountCents: number; requestId: string }) {
    return request<WalletOrder>('/api/wallet/withdrawals', 'POST', payload);
  },
};

// ---------------------------------------------------------------------------
// student verification
// ---------------------------------------------------------------------------
export const verificationApi = {
  mine() {
    return request<StudentVerification | null>('/api/student-verifications');
  },
  submit(payload: {
    studentNo: string;
    realName: string;
    college: string;
    campusId: number;
    evidenceUrl: string | null;
  }) {
    return request<StudentVerification>('/api/student-verifications', 'POST', payload);
  },
};

export const filesApi = {  async upload(file: File): Promise<UploadedFile> {
    const token = getToken();
    const form = new FormData();
    form.append('file', file, file.name);
    const response = await fetch('/api/files', {
      method: 'POST',
      headers: token ? { Authorization: `Bearer ${token}` } : undefined,
      body: form,
    });
    if (!response.ok) {
      throw new BizError('HTTP_ERROR', `文件上传失败（HTTP ${response.status}）`);
    }
    let body: { code?: string; message?: string; data?: UploadedFile };
    try {
      body = (await response.json()) as { code?: string; message?: string; data?: UploadedFile };
    } catch {
      throw new BizError('BAD_RESPONSE', '文件上传响应格式异常');
    }
    if (body.code !== 'OK' || !body.data) {
      throw new BizError(body.code ?? 'UPLOAD_FAILED', body.message ?? '文件上传失败');
    }
    return body.data;
  },
};

// ---------------------------------------------------------------------------
// notifications
// ---------------------------------------------------------------------------
export interface NotificationItem {
  id: string;
  errandId: string;
  type: string;
  content: string;
  time: string;
  read: boolean;
}

export const notificationsApi = {
  list(page = 0, size = 20) {
    return request<NotificationItem[]>(`/api/notifications?page=${page}&size=${size}`);
  },
  unread() {
    return request<{ count: number }>('/api/notifications/unread');
  },
  markRead(id: string) {
    return request<unknown>(`/api/notifications/${encodeURIComponent(id)}/read`, 'POST');
  },
};

// ---------------------------------------------------------------------------
// disputes / arbitration
// ---------------------------------------------------------------------------
export const arbitrationApi = {
  queue(status = 'OPEN') {
    return request<Dispute[]>(`/api/arbitration/disputes?status=${encodeURIComponent(status)}`);
  },
  decide(
    disputeId: string,
    payload: { favor: 'RUNNER' | 'PUBLISHER' | 'SPLIT'; runnerAmountCents?: number; reason: string },
  ) {
    return request<{ result?: string; status?: string }>(
      `/api/arbitration/disputes/${encodeURIComponent(disputeId)}/decide`,
      'POST',
      payload,
    );
  },
};

// ---------------------------------------------------------------------------
// admin console（读接口 + 审核动作；动作端点契约见 README 假设）
// ---------------------------------------------------------------------------
export interface AdminVerification extends StudentVerification {
  username: string;
  displayName: string;
}

export interface AdminWithdrawal extends WalletOrder {
  userId: string;
  username: string;
}

export const adminApi = {
  verifications(query: PageQuery = {}) {
    return request<Paged<AdminVerification>>(
      `/api/admin/student-verifications?status=${encodeURIComponent(query.status ?? '')}` +
        `&cursor=${encodeURIComponent(query.cursor ?? '')}&size=${query.size ?? 20}`,
    );
  },
  reviewVerification(id: string, payload: { decision: 'APPROVE' | 'REJECT'; reason: string }) {
    return request<AdminVerification>(
      `/api/admin/student-verifications/${encodeURIComponent(id)}/review`,
      'POST',
      payload,
    );
  },
  withdrawals(query: PageQuery = {}) {
    return request<Paged<AdminWithdrawal>>(
      `/api/admin/withdrawals?status=${encodeURIComponent(query.status ?? '')}` +
        `&cursor=${encodeURIComponent(query.cursor ?? '')}&size=${query.size ?? 20}`,
    );
  },
  /** 真实后端契约：POST /api/admin/withdrawals/{id}/approve|reject，body {comment}。 */
  reviewWithdrawal(id: string, payload: { decision: 'APPROVE' | 'REJECT'; reason: string }) {
    const action = payload.decision === 'APPROVE' ? 'approve' : 'reject';
    return request<AdminWithdrawal>(
      `/api/admin/withdrawals/${encodeURIComponent(id)}/${action}`,
      'POST',
      { comment: payload.reason },
    );
  },
  disputes(query: PageQuery = {}) {
    return request<Paged<Dispute>>(
      `/api/admin/disputes?status=${encodeURIComponent(query.status ?? '')}` +
        `&cursor=${encodeURIComponent(query.cursor ?? '')}&size=${query.size ?? 20}`,
    );
  },
  reconDiffs(query: PageQuery = {}) {
    return request<Paged<ReconDiff>>(
      `/api/admin/recon-diffs?status=${encodeURIComponent(query.status ?? '')}` +
        `&cursor=${encodeURIComponent(query.cursor ?? '')}&size=${query.size ?? 20}`,
    );
  },
  outbox() {
    return request<OutboxStats>('/api/admin/outbox');
  },
};
