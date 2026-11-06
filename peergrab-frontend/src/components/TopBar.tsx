import { useEffect, useRef, useState } from 'react';
import { useLocation, useNavigate } from 'react-router-dom';
import { useQueryClient } from '@tanstack/react-query';
import { useAuth } from '../auth/AuthProvider';
import { useUnreadQuery, useWalletSummaryQuery } from '../api/queries';
import { queryKeys } from '../api/queries';
import { subscribeWs, subscribeWsAvailability } from '../ws';
import { IDENTITIES } from '../identity';
import { formatCents } from '../utils/money';
import UiIcon, { type UiIconName } from './UiIcon';

interface NavItem {
  path: string;
  label: string;
  icon: UiIconName;
  group: 'task' | 'account' | 'admin';
  testId: string;
  hideForArbitrator?: boolean;
  requireAdmin?: boolean;
}

const baseNavigation: NavItem[] = [
  { path: '/square', label: '任务广场', icon: 'grid', group: 'task', testId: 'nav-square' },
  { path: '/publish', label: '发布任务', icon: 'plus', group: 'task', testId: 'nav-publish', hideForArbitrator: true },
  { path: '/mine', label: '我的任务', icon: 'tasks', group: 'task', testId: 'nav-mine' },
  { path: '/wallet', label: '我的钱包', icon: 'wallet', group: 'account', testId: 'nav-wallet' },
  { path: '/credit', label: '信用中心', icon: 'award', group: 'account', testId: 'nav-credit' },
  { path: '/notifications', label: '消息通知', icon: 'bell', group: 'account', testId: 'nav-notifications' },
  { path: '/verifications', label: '学生认证', icon: 'shield', group: 'account', testId: 'nav-verifications' },
];

/**
 * 侧栏 + 顶栏：导航按角色过滤（仲裁员隐藏发布入口，ADMIN 才显示管理工作台），
 * 余额/未读数走 TanStack Query，WS 只触发失效而不是直接写 UI 状态。
 */
export default function TopBar() {
  const { userId, roles, profile, logout } = useAuth();
  const location = useLocation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const [menuOpen, setMenuOpen] = useState(false);
  const [wsAvailable, setWsAvailable] = useState(true);
  const menuButtonRef = useRef<HTMLButtonElement | null>(null);
  const sidebarRef = useRef<HTMLElement | null>(null);

  const walletQuery = useWalletSummaryQuery();
  const unreadQuery = useUnreadQuery();
  const unread = unreadQuery.data?.count ?? 0;
  const balance = walletQuery.data ? walletQuery.data.availableCents : null;

  const isArbitrator = roles.includes('ARBITRATOR');
  const isAdmin = roles.includes('ADMIN');
  const navigation: NavItem[] = ([
    ...baseNavigation.filter((item) => !(item.hideForArbitrator && isArbitrator)),
    { path: `/users/${userId ?? ''}`, label: '我的主页', icon: 'activity', group: 'account', testId: 'nav-profile' },
    { path: '/admin', label: '管理工作台', icon: 'shield', group: 'admin', testId: 'nav-admin', requireAdmin: true },
  ] as NavItem[]).filter((item) => !(item.requireAdmin && !isAdmin));

  useEffect(() => {
    const unsubscribeWs = subscribeWs((event) => {
      if (event.type === 'notification.new') {
        void queryClient.invalidateQueries({ queryKey: queryKeys.unread });
        void queryClient.invalidateQueries({ queryKey: queryKeys.wallet });
      }
    });
    const unsubscribeAvailability = subscribeWsAvailability(setWsAvailable);
    const refresh = () => {
      void queryClient.invalidateQueries({ queryKey: queryKeys.unread });
      void queryClient.invalidateQueries({ queryKey: queryKeys.wallet });
    };
    window.addEventListener('peergrab:notification-read', refresh);
    window.addEventListener('peergrab:wallet-changed', refresh);
    return () => {
      unsubscribeWs();
      unsubscribeAvailability();
      window.removeEventListener('peergrab:notification-read', refresh);
      window.removeEventListener('peergrab:wallet-changed', refresh);
    };
  }, [queryClient, userId]);

  useEffect(() => {
    setMenuOpen(false);
  }, [location.pathname]);

  const closeMenu = () => {
    setMenuOpen(false);
    window.setTimeout(() => menuButtonRef.current?.focus(), 0);
  };

  useEffect(() => {
    if (!menuOpen) return;
    const sidebar = sidebarRef.current;
    const focusables = () =>
      Array.from(sidebar?.querySelectorAll<HTMLElement>('a[href], button:not([disabled])') ?? []);
    focusables()[0]?.focus();
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key === 'Escape') {
        event.preventDefault();
        closeMenu();
        return;
      }
      if (event.key !== 'Tab') return;
      const items = focusables();
      if (items.length === 0) return;
      const first = items[0];
      const last = items[items.length - 1];
      if (event.shiftKey && document.activeElement === first) {
        event.preventDefault();
        last.focus();
      } else if (!event.shiftKey && document.activeElement === last) {
        event.preventDefault();
        first.focus();
      }
    };
    window.addEventListener('keydown', onKeyDown);
    return () => window.removeEventListener('keydown', onKeyDown);
  }, [menuOpen]);

  const current = IDENTITIES.find((identity) => identity.userId === userId);
  const displayName = profile?.displayName || current?.name || `用户 ${userId}`;
  const initials = displayName.slice(0, 1) || '我';
  const pathname = location.pathname;
  const activeHref = pathname.startsWith('/detail/') || pathname === '/' ? '/square' : pathname;
  const activeSection = pathname.startsWith('/detail/')
    ? '任务详情'
    : (navigation.find((item) => activeHref === item.path || activeHref.startsWith(`${item.path}/`))?.label ?? '任务广场');

  const handleLogout = async () => {
    await logout();
    navigate('/login', { replace: true });
  };

  const renderNav = (group: NavItem['group']) =>
    navigation
      .filter((item) => item.group === group)
      .map((item) => {
        const active = activeHref === item.path || activeHref.startsWith(`${item.path}/`);
        return (
          <a
            key={item.path}
            className={`nav-item${active ? ' active' : ''}`}
            href={`#${item.path}`}
            aria-current={active ? 'page' : undefined}
            data-testid={item.testId}
            onClick={() => closeMenu()}
          >
            <span className="nav-icon"><UiIcon name={item.icon} size={19} /></span>
            <span className="nav-label">{item.label}</span>
            {item.path === '/notifications' && unread > 0 && (
              <span className="nav-badge">{unread > 99 ? '99+' : unread}</span>
            )}
            {active && item.path !== '/notifications' && <span className="nav-current-dot" />}
          </a>
        );
      });

  return (
    <>
      {menuOpen && (
        <button className="sidebar-backdrop" aria-label="关闭导航" onClick={closeMenu} data-testid="sidebar-backdrop" />
      )}
      <aside
        className={`sidebar${menuOpen ? ' sidebar-open' : ''}`}
        aria-label="主导航"
        ref={sidebarRef}
        data-testid="sidebar"
      >
        <button type="button" className="sidebar-close-btn" aria-label="关闭导航" onClick={closeMenu}>
          <UiIcon name="close" size={18} />
        </button>
        <a className="sidebar-brand" href="#/square" onClick={() => closeMenu()}>
          <span className="brand-mark"><UiIcon name="zap" size={21} /></span>
          <span className="brand-copy"><strong>PeerGrab</strong><small>校园跑腿服务</small></span>
        </a>

        <nav className="sidebar-nav" aria-label="功能导航">
          <div className="sidebar-section-label">工作台</div>
          {renderNav('task')}
          <div className="sidebar-section-label section-label-spaced">我的账户</div>
          {renderNav('account')}
          {isAdmin && (
            <>
              <div className="sidebar-section-label section-label-spaced">平台管理</div>
              {renderNav('admin')}
            </>
          )}
        </nav>

        <div className="sidebar-bottom">
          <div className="sidebar-guide">
            <span className="guide-icon"><UiIcon name={isArbitrator ? 'shield' : 'sparkles'} size={18} /></span>
            {isArbitrator ? (
              <>
                <strong>仲裁与审核工作台</strong>
                <p>在争议任务里核对证据，决定托管资金的去向。</p>
                {isAdmin && <a href="#/admin" onClick={() => closeMenu()}>进入管理台 <UiIcon name="arrowRight" size={14} /></a>}
              </>
            ) : (
              <>
                <strong>从一件小事开始</strong>
                <p>发出需求，校园里的伙伴会及时响应。</p>
                <a href="#/publish" onClick={() => closeMenu()}>发布一个任务 <UiIcon name="arrowRight" size={14} /></a>
              </>
            )}
          </div>
          <div className="sidebar-profile">
            <span className="profile-avatar">{initials}</span>
            <span className="profile-copy">
              <strong>{displayName}</strong>
              <small>{roles.length > 0 ? roles.join(' · ') : '访客'}</small>
            </span>
            <button className="profile-logout" onClick={() => void handleLogout()} aria-label="退出登录" title="退出登录">
              <UiIcon name="logOut" size={18} />
            </button>
          </div>
        </div>
      </aside>

      <header className="workspace-topbar">
        <div className="workspace-location">
          <button
            ref={menuButtonRef}
            className="mobile-menu-btn"
            onClick={() => setMenuOpen(true)}
            aria-label="打开导航"
            aria-expanded={menuOpen}
            data-testid="nav-menu-button"
          >
            <UiIcon name="menu" size={21} />
          </button>
          <span className="workspace-crumb-root">工作台</span><UiIcon name="chevronRight" size={15} />
          <strong className="workspace-crumb-current">{activeSection}</strong>
        </div>
        <div className="workspace-tools">
          {!wsAvailable && (
            <span className="ws-degraded-pill" title="实时连接不可用，页面会定时刷新" data-testid="ws-degraded">
              实时已降级
            </span>
          )}
          <span className="environment-pill"><span /> 在线演示</span>
          <a className="topbar-balance" href="#/wallet" title="查看我的钱包">
            <UiIcon name="wallet" size={17} /> {balance === null ? '余额加载中' : formatCents(balance)}
          </a>
          <a className="topbar-notice" href="#/notifications" aria-label={`消息通知${unread ? `，${unread}条未读` : ''}`}>
            <UiIcon name="bell" size={19} />{unread > 0 && <span className="notice-dot" />}
          </a>
          <span className="topbar-avatar" title={displayName}>{initials}</span>
        </div>
      </header>
    </>
  );
}
