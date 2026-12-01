import { QueryClient } from '@tanstack/react-query';

/**
 * 全局 QueryClient：企业级 SPA 里所有服务端状态都经由这里。
 * - 10s staleTime 与原有 30s 轮询/WS 失效配合，避免页面切换时重复打接口；
 * - 不自动 window focus 重取，保持演示环境安静；
 * - 401 刷新由底层 http client 处理，query 层只重试一次网络抖动。
 */
export const queryClient = new QueryClient({
  defaultOptions: {
    queries: {
      staleTime: 10_000,
      refetchOnWindowFocus: false,
      retry: 1,
    },
    mutations: {
      retry: 0,
    },
  },
});
