import { newRequestId } from '../utils/requestId';
import { BizError } from '../api';
import { formatCents } from '../utils/money';

type Operation = 'recharge' | 'withdraw';
interface PendingPayment {
  requestId: string;
  amountCents: number;
}

const pendingInMemory = new Map<string, PendingPayment>();
const finalErrors = new Set(['INVALID_ARGUMENT', 'REQUEST_CONFLICT', 'PAYMENT_FAILED', 'WITHDRAW_INSUFFICIENT']);

export async function submitPayment<T extends { status: string }>(
  userId: number,
  operation: Operation,
  amountCents: number,
  send: (requestId: string) => Promise<T>,
): Promise<T> {
  const key = `peergrab_payment:${userId}:${operation}`;
  let pending = pendingInMemory.get(key);
  if (!pending) {
    try {
      const stored = JSON.parse(sessionStorage.getItem(key) ?? 'null') as PendingPayment | null;
      if (stored && typeof stored.requestId === 'string' && Number.isSafeInteger(stored.amountCents)) {
        pending = stored;
      }
    } catch {
      // Continue with tab-local memory when storage is unavailable.
    }
  }
  if (pending && pending.amountCents !== amountCents) {
    throw new BizError('PAYMENT_PROCESSING', `上一笔结果待确认，请按原金额 ${formatCents(pending.amountCents)} 重试`);
  }
  pending ??= { requestId: newRequestId(), amountCents };
  pendingInMemory.set(key, pending);
  try {
    sessionStorage.setItem(key, JSON.stringify(pending));
  } catch {
    // The request can still be retried in the current tab.
  }
  const clear = () => {
    pendingInMemory.delete(key);
    try {
      sessionStorage.removeItem(key);
    } catch {
      // Browser storage is optional.
    }
  };

  try {
    const result = await send(pending.requestId);
    // PENDING withdrawal confirms that an application exists. PENDING recharge
    // still awaits its channel result and must be recovered with the same key.
    if (operation === 'withdraw' || result.status !== 'PENDING') clear();
    return result;
  } catch (failure) {
    if (failure instanceof BizError && finalErrors.has(failure.code)) clear();
    throw failure;
  }
}
