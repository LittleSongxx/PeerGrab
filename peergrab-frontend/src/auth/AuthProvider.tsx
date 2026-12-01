import {
  createContext,
  useCallback,
  useContext,
  useEffect,
  useMemo,
  useRef,
  useState,
  type ReactNode,
} from 'react';
import { useQueryClient } from '@tanstack/react-query';
import {
  getRole,
  getRoles,
  getUserId,
  getUserName,
  login as apiLogin,
  logout as apiLogout,
  registerUser,
  setSessionRoles,
} from '../api';
import { authApi } from '../api/client';
import type { RegisterPayload, UserProfile, UserRole } from '../api/types';

interface AuthContextValue {
  userId: number | null;
  username: string;
  displayName: string;
  roles: UserRole[];
  profile: UserProfile | null;
  isAuthenticated: boolean;
  hasRole: (...roles: UserRole[]) => boolean;
  login: (identifier: number | string, password: string) => Promise<void>;
  register: (payload: RegisterPayload) => Promise<void>;
  logout: () => Promise<void>;
  refreshProfile: () => Promise<void>;
}

const AuthContext = createContext<AuthContextValue | null>(null);

function readName(): string {
  try {
    return localStorage.getItem('peergrab_display_name') || '';
  } catch {
    return '';
  }
}

function sessionScope(): string {
  return JSON.stringify([getUserId(), getRoles().slice().sort()]);
}

export function AuthProvider({ children }: { children: ReactNode }) {
  const queryClient = useQueryClient();
  const [userId, setUserId] = useState<number | null>(() => getUserId());
  const [roles, setRoles] = useState<UserRole[]>(() => getRoles());
  const [username, setUsername] = useState<string>(() => getUserName());
  const [displayName, setDisplayName] = useState<string>(() => readName());
  const [profile, setProfile] = useState<UserProfile | null>(null);
  const scope = useRef(sessionScope());

  // 登录/刷新/登出/跨标签同步都会派发 auth-changed；这里统一重新读取本地事实。
  useEffect(() => {
    const sync = () => {
      const nextScope = sessionScope();
      if (scope.current !== nextScope) {
        scope.current = nextScope;
        queryClient.clear();
        setProfile(null);
      }
      setUserId(getUserId());
      setRoles(getRoles());
      setUsername(getUserName());
      setDisplayName(readName());
    };
    sync();
    window.addEventListener('peergrab:auth-changed', sync);
    return () => window.removeEventListener('peergrab:auth-changed', sync);
  }, [queryClient]);

  const refreshProfile = useCallback(async () => {
    if (getUserId() === null) return;
    const startedScope = sessionScope();
    try {
      const me = await authApi.me();
      if (sessionScope() !== startedScope) return;
      setProfile(me);
      setRoles(me.roles);
      setDisplayName(me.displayName);
      const primaryRole: UserRole = me.roles.includes('ADMIN')
        ? 'ADMIN'
        : me.roles.includes('ARBITRATOR')
          ? 'ARBITRATOR'
          : me.roles[0] ?? 'USER';
      setSessionRoles(me.roles, primaryRole);
      const nextScope = sessionScope();
      if (scope.current !== nextScope) {
        scope.current = nextScope;
        queryClient.clear();
      }
      try {
        localStorage.setItem('peergrab_display_name', me.displayName);
      } catch {
        // 存储不可用时仅内存生效。
      }
    } catch {
      // 资料接口失败不影响主流程；角色仍以登录响应为准。
    }
  }, [queryClient]);

  useEffect(() => {
    if (userId !== null) void refreshProfile();
  }, [userId, refreshProfile]);

  const login = useCallback(
    async (identifier: number | string, password: string) => {
      await apiLogin(identifier, password);
      queryClient.clear();
      setUserId(getUserId());
      setRoles(getRoles());
      setUsername(getUserName());
      setDisplayName(readName());
    },
    [queryClient],
  );

  const register = useCallback(
    async (payload: RegisterPayload) => {
      await registerUser(payload);
      queryClient.clear();
      setUserId(getUserId());
      setRoles(getRoles());
      setUsername(getUserName());
      setDisplayName(readName());
    },
    [queryClient],
  );

  const logout = useCallback(() => apiLogout(), []);

  const value = useMemo<AuthContextValue>(
    () => ({
      userId,
      username,
      displayName,
      roles,
      profile,
      isAuthenticated: userId !== null,
      hasRole: (...wanted: UserRole[]) => wanted.some((role) => roles.includes(role)),
      login,
      register,
      logout,
      refreshProfile,
    }),
    [userId, username, displayName, roles, profile, login, register, logout, refreshProfile],
  );

  return <AuthContext.Provider value={value}>{children}</AuthContext.Provider>;
}

export function useAuth(): AuthContextValue {
  const context = useContext(AuthContext);
  if (!context) throw new Error('useAuth 必须在 AuthProvider 内使用');
  return context;
}

/** 兼容旧页面的单角色判断：ADMIN / ARBITRATOR 优先，其次 USER。 */
export function primaryRole(): UserRole {
  const role = getRole();
  if (role === 'ARBITRATOR') return 'ARBITRATOR';
  const roles = getRoles();
  return roles[0] ?? 'USER';
}
