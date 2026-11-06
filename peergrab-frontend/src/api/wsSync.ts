import { useEffect } from 'react';
import { useQueryClient } from '@tanstack/react-query';
import { subscribeWs } from '../ws';

/**
 * WS 事件 → 查询失效映射：实时推送只负责“告诉前端数据变了”，
 * 由 TanStack Query 重新拉取权威状态（与原先的 silentRefresh 同语义）。
 */
export function useWsQuerySync(): void {
  const client = useQueryClient();
  useEffect(() => {
    return subscribeWs((event) => {
      switch (event.type) {
        case 'errand.status':
          void client.invalidateQueries({ queryKey: ['errands'] });
          void client.invalidateQueries({ queryKey: ['arbitration'] });
          void client.invalidateQueries({ queryKey: ['wallet'] });
          break;
        case 'notification.new':
          void client.invalidateQueries({ queryKey: ['notifications'] });
          void client.invalidateQueries({ queryKey: ['wallet'] });
          break;
        case 'credit.changed':
          void client.invalidateQueries({ queryKey: ['credit'] });
          void client.invalidateQueries({ queryKey: ['users'] });
          break;
        default:
          break;
      }
    });
  }, [client]);
}
