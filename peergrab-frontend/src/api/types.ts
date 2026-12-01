// 企业级前端的领域类型：与 Phase 9 后端契约一一对应，接口路径集中在 client.ts。
import type { Cents } from '../utils/money';

export type UserRole = 'USER' | 'ARBITRATOR' | 'ADMIN';

export interface AuthSession {
  accessToken: string;
  refreshToken: string | null;
  userId: number;
  username: string;
  displayName: string;
  roles: UserRole[];
}

export interface UserProfile {
  userId: string;
  username: string;
  displayName: string;
  roles: UserRole[];
  campusId: number;
  creditScore: number;
  verifiedStudent: boolean;
  ratingAvg: number;
  reviewCount: number;
  completedCount: number;
  joinedAt: string;
}

export interface CampusBuilding {
  id: string;
  name: string;
  campusId: number;
  distanceMeters: number;
}

export interface QuoteLine {
  label: string;
  amountCents: Cents;
}

export interface ErrandQuote {
  rewardCents: Cents;
  distanceMeters: number;
  distanceText: string;
  pickupFloor: number;
  deliveryFloor: number;
  lines?: QuoteLine[];
  feeCents: Cents;
  /** 平台服务费（后端把整笔报价放在 rewardCents/totalCents；本字段为 0 时只展示总价） */
  platformFeeCents?: Cents;
  totalCents: Cents;
  commissionCents: Cents;
}

export interface BuildingRef {
  id: string;
  name: string;
}

export interface Review {
  id: string;
  errandId: string;
  errandTitle?: string;
  fromUserId: string;
  fromDisplayName?: string;
  toUserId: string;
  rating: number;
  comment: string;
  tags: string[];
  createdAt: string;
}

export interface DisputeEvidence {
  id: string;
  uploaderId: string;
  description: string;
  fileUrl: string | null;
  fileName: string | null;
  createdAt: string;
}

export interface Dispute {
  id: string;
  errandId: string;
  errandTitle?: string;
  status: 'OPEN' | 'DECIDED';
  openedBy: string;
  reason: string;
  evidence: DisputeEvidence[];
  favor: 'RUNNER' | 'PUBLISHER' | 'SPLIT' | null;
  runnerAmountCents: Cents | null;
  reasonOfDecision: string | null;
  decidedAt: string | null;
  createdAt: string;
}

export interface StudentVerification {
  id: string;
  userId: string;
  status: 'PENDING' | 'APPROVED' | 'REJECTED';
  studentNo: string;
  realName: string;
  college: string;
  campusId: number;
  evidenceUrl: string | null;
  reason: string | null;
  submittedAt: string;
  reviewedAt: string | null;
}

export interface WalletOrder {
  id: string;
  userId?: string;
  amountCents: Cents;
  status: 'PENDING' | 'PAYING' | 'SUCCEEDED' | 'APPROVED' | 'REJECTED' | 'COMPLETED' | 'FAILED' | 'CANCELLED';
  channel: string;
  account: string;
  note: string | null;
  createdAt: string;
  reviewedAt: string | null;
}

export interface ReconDiff {
  id: string;
  bizType: string;
  bizNo: string;
  expectedCents: Cents;
  actualCents: Cents;
  diffCents: Cents;
  status: string;
  createdAt: string;
}

export interface OutboxStats {
  total: number;
  pending: number;
  sent: number;
  dead: number;
  oldestPendingSeconds: number;
  byTopic: { topic: string; pending: number }[];
}

export interface Paged<T> {
  items: T[];
  nextCursor: string;
}

export interface PageQuery {
  cursor?: string;
  size?: number;
  status?: string;
}

export interface UploadedFile {
  fileId: string;
  url: string;
  fileName: string;
  size: number;
}

export interface QuoteDraft {
  rewardCents: number;
  pickupBuildingId: string;
  deliveryBuildingId: string;
  pickupFloor: number;
  deliveryFloor: number;
  type: string;
}

export interface PublishDraft extends QuoteDraft {
  title: string;
  slotTotal: number;
}

export interface RegisterPayload {
  username: string;
  password: string;
  displayName: string;
  campusId: number;
  studentNo?: string;
}
