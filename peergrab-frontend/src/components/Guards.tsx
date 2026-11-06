import type { ReactNode } from 'react';
import { Navigate, useLocation } from 'react-router-dom';
import { useAuth } from '../auth/AuthProvider';
import type { UserRole } from '../api/types';

/** 已登录守卫：未登录跳登录页，并带上来源以便登录后回跳。 */
export function RequireAuth({ children }: { children: ReactNode }) {
  const { isAuthenticated } = useAuth();
  const location = useLocation();
  if (!isAuthenticated) return <Navigate to="/login" replace state={{ from: location.pathname }} />;
  return <>{children}</>;
}

/** 角色守卫：roles 数组任一命中即可；无权限回到广场而不是白屏。 */
export function RequireRole({ anyOf, children }: { anyOf: UserRole[]; children: ReactNode }) {
  const { isAuthenticated, roles } = useAuth();
  const location = useLocation();
  if (!isAuthenticated) return <Navigate to="/login" replace state={{ from: location.pathname }} />;
  if (!anyOf.some((role) => roles.includes(role))) return <Navigate to="/square" replace />;
  return <>{children}</>;
}
