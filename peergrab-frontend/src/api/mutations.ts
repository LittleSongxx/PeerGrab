// 变更 hooks：所有写操作集中在这里，统一失效相关查询并广播余额变化事件。
import { useMutation, useQueryClient } from '@tanstack/react-query';
import { adminApi, arbitrationApi, errandsApi, filesApi, verificationApi, walletApi } from './client';
import type { UploadedFile } from './types';
import { queryKeys } from './queries';
import { useAuth } from '../auth/AuthProvider';
import { submitPayment } from './paymentRequests';

function useInvalidate() {
  const client = useQueryClient();
  return (keys: ReadonlyArray<readonly unknown[]>) =>
    Promise.all(keys.map((queryKey) => client.invalidateQueries({ queryKey })));
}

export function usePublishMutation() {
  const invalidate = useInvalidate();
  return useMutation({
    mutationFn: (input: { draft: import('./types').PublishDraft; requestId: string }) =>
      errandsApi.publish(input.draft, input.requestId),
    onSuccess: async () => {
      window.dispatchEvent(new Event('peergrab:wallet-changed'));
      await invalidate([queryKeys.errands, queryKeys.wallet, queryKeys.ledger]);
    },
  });
}

export function useActionMutation() {
  const invalidate = useInvalidate();
  return useMutation({
    mutationFn: (input: {
      id: string;
      action: 'confirm' | 'pickup' | 'deliver' | 'settle' | 'cancel' | 'dispute' | 'grab';
    }) => errandsApi.action(input.id, input.action),
    onSuccess: async (_data, input) => {
      window.dispatchEvent(new Event('peergrab:wallet-changed'));
      await invalidate([
        queryKeys.errandDetail(input.id),
        queryKeys.timeline(input.id),
        queryKeys.errands,
        queryKeys.wallet,
        queryKeys.ledger,
        ['users'],
      ]);
    },
  });
}

export function useReviewMutation(errandId: string) {
  const invalidate = useInvalidate();
  return useMutation({
    mutationFn: (payload: { rating: number; comment: string; tags: string[] }) =>
      errandsApi.createReview(errandId, payload),
    onSuccess: async () => {
      await invalidate([
        queryKeys.reviews(errandId),
        queryKeys.errandDetail(errandId),
        ['users'],
      ]);
    },
  });
}

export function useEvidenceMutation(errandId: string) {
  const invalidate = useInvalidate();
  return useMutation({
    mutationFn: (payload: { description: string; fileUrl?: string; fileName?: string }) =>
      errandsApi.addEvidence(errandId, payload),
    onSuccess: async () => {
      await invalidate([queryKeys.dispute(errandId), queryKeys.errandDetail(errandId)]);
    },
  });
}

export function useRechargeMutation() {
  const invalidate = useInvalidate();
  const { userId } = useAuth();
  return useMutation({
    mutationFn: ({ amountCents }: { amountCents: number }) => {
      if (userId === null) throw new Error('请先登录');
      return submitPayment(userId, 'recharge', amountCents,
        (requestId) => walletApi.recharge({ amountCents, requestId }));
    },
    onSuccess: async () => {
      window.dispatchEvent(new Event('peergrab:wallet-changed'));
      await invalidate([queryKeys.wallet, queryKeys.ledger, queryKeys.recharges]);
    },
  });
}

export function useWithdrawMutation() {
  const invalidate = useInvalidate();
  const { userId } = useAuth();
  return useMutation({
    mutationFn: ({ amountCents }: { amountCents: number }) => {
      if (userId === null) throw new Error('请先登录');
      return submitPayment(userId, 'withdraw', amountCents,
        (requestId) => walletApi.withdraw({ amountCents, requestId }));
    },
    onSuccess: async () => {
      window.dispatchEvent(new Event('peergrab:wallet-changed'));
      await invalidate([queryKeys.wallet, queryKeys.ledger, queryKeys.withdrawals]);
    },
  });
}

export function useUploadMutation() {
  return useMutation<UploadedFile, Error, File>({ mutationFn: (file: File) => filesApi.upload(file) });
}

export function useSubmitVerificationMutation() {
  const invalidate = useInvalidate();
  return useMutation({
    mutationFn: (payload: {
      studentNo: string;
      realName: string;
      college: string;
      campusId: number;
      evidenceUrl: string | null;
    }) => verificationApi.submit(payload),
    onSuccess: async () => {
      await invalidate([queryKeys.verification, ['users']]);
    },
  });
}

export function useReviewVerificationMutation() {
  const invalidate = useInvalidate();
  return useMutation({
    mutationFn: (input: { id: string; decision: 'APPROVE' | 'REJECT'; reason: string }) =>
      adminApi.reviewVerification(input.id, { decision: input.decision, reason: input.reason }),
    onSuccess: async () => {
      await invalidate([['admin', 'verifications'], ['users']]);
    },
  });
}

export function useReviewWithdrawalMutation() {
  const invalidate = useInvalidate();
  return useMutation({
    mutationFn: (input: { id: string; decision: 'APPROVE' | 'REJECT'; reason: string }) =>
      adminApi.reviewWithdrawal(input.id, { decision: input.decision, reason: input.reason }),
    onSuccess: async () => {
      await invalidate([['admin', 'withdrawals'], queryKeys.wallet]);
    },
  });
}

export function useDecideDisputeMutation() {
  const invalidate = useInvalidate();
  return useMutation({
    mutationFn: (input: {
      disputeId: string;
      favor: 'RUNNER' | 'PUBLISHER' | 'SPLIT';
      runnerAmountCents?: number;
      reason: string;
    }) =>
      arbitrationApi.decide(input.disputeId, {
        favor: input.favor,
        runnerAmountCents: input.runnerAmountCents,
        reason: input.reason,
      }),
    onSuccess: async () => {
      window.dispatchEvent(new Event('peergrab:wallet-changed'));
      await invalidate([
        ['admin', 'disputes'],
        ['arbitration'],
        queryKeys.errands,
        queryKeys.wallet,
        queryKeys.ledger,
      ]);
    },
  });
}
