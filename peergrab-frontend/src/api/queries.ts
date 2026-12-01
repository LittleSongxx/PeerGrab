// 查询 hooks：服务端状态全部走 TanStack Query，WS 事件/变更操作负责失效。
import { keepPreviousData, useInfiniteQuery, useQuery } from '@tanstack/react-query';
import {
  adminApi,
  arbitrationApi,
  campusApi,
  errandsApi,
  notificationsApi,
  usersApi,
  verificationApi,
  walletApi,
} from './client';
import type { PageQuery, QuoteDraft } from './types';
import { useAuth } from '../auth/AuthProvider';

function useViewerKey(base: readonly unknown[]) {
  const { userId, roles } = useAuth();
  return [...base, { userId, roles: roles.slice().sort() }] as const;
}

export const queryKeys = {
  buildings: (campusId: number) => ['campus', campusId, 'buildings'] as const,
  quote: (draft: QuoteDraft | null) => ['errands', 'quote', draft] as const,
  errands: ['errands'] as const,
  errandList: (campusId: number) => ['errands', 'list', campusId] as const,
  errandDetail: (id: string) => ['errands', 'detail', id] as const,
  timeline: (id: string) => ['errands', 'timeline', id] as const,
  reviews: (id: string) => ['errands', 'reviews', id] as const,
  dispute: (id: string) => ['errands', 'dispute', id] as const,
  wallet: ['wallet'] as const,
  ledger: ['wallet', 'ledger'] as const,
  recharges: ['wallet', 'recharges'] as const,
  withdrawals: ['wallet', 'withdrawals'] as const,
  unread: ['notifications', 'unread'] as const,
  notifications: ['notifications'] as const,
  credit: ['credit'] as const,
  verification: ['verification', 'me'] as const,
  profile: (userId: string) => ['users', userId] as const,
  profileReviews: (userId: string) => ['users', userId, 'reviews'] as const,
  adminVerifications: (status: string) => ['admin', 'verifications', status] as const,
  adminWithdrawals: (status: string) => ['admin', 'withdrawals', status] as const,
  adminDisputes: (status: string) => ['admin', 'disputes', status] as const,
  adminRecon: (status: string) => ['admin', 'recon', status] as const,
  adminOutbox: ['admin', 'outbox'] as const,
  arbitrationQueue: (status: string) => ['arbitration', 'disputes', status] as const,
};

const LIVE_REFETCH_MS = 30_000;

// ---------------------------------------------------------------------------
// campus / errands
// ---------------------------------------------------------------------------
export function useBuildingsQuery(campusId = 1) {
  return useQuery({
    queryKey: queryKeys.buildings(campusId),
    queryFn: () => campusApi.buildings(campusId),
    staleTime: 5 * 60_000,
  });
}

/** 实时报价：输入完整时请求 /api/errands/quote，切换输入时保留上一份结果避免闪烁。 */
export function useQuoteQuery(draft: QuoteDraft | null) {
  const enabled =
    !!draft &&
    draft.rewardCents > 0 &&
    !!draft.pickupBuildingId &&
    !!draft.deliveryBuildingId &&
    draft.pickupFloor >= 1 &&
    draft.deliveryFloor >= 1;
  return useQuery({
    queryKey: queryKeys.quote(draft),
    queryFn: () => errandsApi.quote(draft as QuoteDraft),
    enabled,
    placeholderData: keepPreviousData,
    staleTime: 15_000,
    retry: false,
  });
}

export function useErrandListQuery(campusId = 1) {
  return useInfiniteQuery({
    queryKey: useViewerKey(queryKeys.errandList(campusId)),
    queryFn: ({ pageParam }) => errandsApi.list({ campusId, cursor: pageParam }),
    initialPageParam: '',
    getNextPageParam: (last) => last.nextCursor || undefined,
    refetchInterval: LIVE_REFETCH_MS,
    refetchIntervalInBackground: false,
    // 列表失败要立即展示错误态（旧 ui_smoke 的「任务加载失败/重新加载」契约）。
    retry: 0,
  });
}

export function useErrandDetailQuery(id: string) {
  return useQuery({
    queryKey: useViewerKey(queryKeys.errandDetail(id)),
    queryFn: () => errandsApi.detail(id),
    enabled: !!id,
    refetchInterval: LIVE_REFETCH_MS,
    refetchIntervalInBackground: false,
    // 迟到响应守卫：id 变化后旧请求只更新旧 key，不会覆盖当前页面。
    retry: 0,
  });
}

export function useTimelineQuery(id: string) {
  return useQuery({
    queryKey: useViewerKey(queryKeys.timeline(id)),
    queryFn: () => errandsApi.timeline(id),
    enabled: !!id,
  });
}

export function useErrandReviewsQuery(id: string) {
  return useQuery({
    queryKey: useViewerKey(queryKeys.reviews(id)),
    queryFn: () => errandsApi.reviews(id),
    enabled: !!id,
  });
}

export function useDisputeQuery(id: string, enabled: boolean) {
  return useQuery({
    queryKey: useViewerKey(queryKeys.dispute(id)),
    queryFn: () => errandsApi.dispute(id),
    enabled: !!id && enabled,
    retry: 0,
  });
}

// ---------------------------------------------------------------------------
// wallet
// ---------------------------------------------------------------------------
export function useWalletSummaryQuery() {
  return useQuery({
    queryKey: useViewerKey(queryKeys.wallet),
    queryFn: () => walletApi.summary(),
    refetchInterval: LIVE_REFETCH_MS,
    refetchIntervalInBackground: false,
  });
}

export function useLedgerQuery() {
  return useInfiniteQuery({
    queryKey: useViewerKey(queryKeys.ledger),
    queryFn: ({ pageParam }) => walletApi.ledger(pageParam),
    initialPageParam: '',
    getNextPageParam: (last) => last.nextCursor || undefined,
  });
}

export function useRechargesQuery() {
  return useQuery({ queryKey: useViewerKey(queryKeys.recharges), queryFn: () => walletApi.recharges(), refetchInterval: LIVE_REFETCH_MS });
}

export function useWithdrawalsQuery() {
  return useQuery({ queryKey: useViewerKey(queryKeys.withdrawals), queryFn: () => walletApi.withdrawals(), refetchInterval: LIVE_REFETCH_MS });
}

export function useUnreadQuery() {
  return useQuery({
    queryKey: useViewerKey(queryKeys.unread),
    queryFn: () => notificationsApi.unread(),
    refetchInterval: LIVE_REFETCH_MS,
    refetchIntervalInBackground: false,
  });
}

// ---------------------------------------------------------------------------
// verification / profile
// ---------------------------------------------------------------------------
export function useMyVerificationQuery() {
  return useQuery({ queryKey: useViewerKey(queryKeys.verification), queryFn: () => verificationApi.mine(), retry: 0 });
}

export function useProfileQuery(userId: string) {
  return useQuery({
    queryKey: useViewerKey(queryKeys.profile(userId)),
    queryFn: () => usersApi.get(userId),
    enabled: !!userId,
  });
}

export function useUserReviewsQuery(userId: string) {
  return useQuery({
    queryKey: useViewerKey(queryKeys.profileReviews(userId)),
    queryFn: () => usersApi.reviews(userId),
    enabled: !!userId,
  });
}

// ---------------------------------------------------------------------------
// admin（全部走 ADMIN 守卫页面）
// ---------------------------------------------------------------------------
export function useAdminVerificationsQuery(status: string) {
  return useQuery({
    queryKey: useViewerKey(queryKeys.adminVerifications(status)),
    queryFn: () => adminApi.verifications({ status }),
  });
}

export function useAdminWithdrawalsQuery(status: string) {
  return useQuery({
    queryKey: useViewerKey(queryKeys.adminWithdrawals(status)),
    queryFn: () => adminApi.withdrawals({ status }),
    refetchInterval: LIVE_REFETCH_MS,
  });
}

export function useAdminDisputesQuery(status: string) {
  return useQuery({
    queryKey: useViewerKey(queryKeys.adminDisputes(status)),
    queryFn: () => adminApi.disputes({ status }),
    refetchInterval: LIVE_REFETCH_MS,
  });
}

export function useAdminReconQuery(status: string) {
  return useQuery({
    queryKey: useViewerKey(queryKeys.adminRecon(status)),
    queryFn: () => adminApi.reconDiffs({ status }),
  });
}

export function useAdminOutboxQuery() {
  return useQuery({ queryKey: useViewerKey(queryKeys.adminOutbox), queryFn: () => adminApi.outbox() });
}

export function useArbitrationQueueQuery(status: string) {
  return useQuery({
    queryKey: useViewerKey(queryKeys.arbitrationQueue(status)),
    queryFn: () => arbitrationApi.queue(status),
  });
}

export type { PageQuery };
