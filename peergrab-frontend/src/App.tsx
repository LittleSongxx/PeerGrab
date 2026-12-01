import { Suspense, lazy, useEffect } from 'react';
import { QueryClientProvider } from '@tanstack/react-query';
import { HashRouter, Route, Routes, useLocation } from 'react-router-dom';
import { queryClient } from './lib/queryClient';
import { AuthProvider, useAuth } from './auth/AuthProvider';
import { useWsQuerySync } from './api/wsSync';
import ToastHost from './components/ToastHost';
import TopBar from './components/TopBar';
import AppRoutes from './router';
import { connectWs, disconnectWs } from './ws';

const Login = lazy(() => import('./pages/Login'));
const Register = lazy(() => import('./pages/Register'));

/** 未登录时只暴露登录/注册；其余路径一律显示登录页（旧行为契约）。 */
function PublicRoutes() {
  return (
    <Suspense fallback={<div className="loading-state" role="status">正在加载登录页…</div>}>
      <Routes>
        <Route path="/register" element={<Register />} />
        <Route path="*" element={<Login />} />
      </Routes>
    </Suspense>
  );
}

function AppShell() {
  useWsQuerySync();

  useEffect(() => {
    connectWs();
    return () => disconnectWs();
  }, []);
  const location = useLocation();

  useEffect(() => {
    document.getElementById('main-content')?.scrollTo({ top: 0, behavior: 'auto' });
  }, [location.pathname]);

  return (
    <>
      <ToastHost />
      <div className="app-shell">
        <a
          className="skip-link"
          href="#main-content"
          onClick={(event) => {
            // HashRouter 下不能直接改 hash，否则会被当成路由。
            event.preventDefault();
            const main = document.getElementById('main-content');
            main?.focus();
            main?.scrollIntoView({ block: 'start' });
          }}
        >
          跳到主要内容
        </a>
        <TopBar />
        <main className="main" id="main-content" tabIndex={-1}>
          <div className="page-container">
            <Suspense fallback={<div className="loading-state" role="status">正在加载页面…</div>}>
              <AppRoutes />
            </Suspense>
          </div>
        </main>
      </div>
    </>
  );
}

function Root() {
  const { isAuthenticated, userId, roles } = useAuth();
  if (!isAuthenticated) {
    return (
      <>
        <ToastHost />
        <PublicRoutes />
      </>
    );
  }
  return <AppShell key={JSON.stringify([userId, roles.slice().sort()])} />;
}

export default function App() {
  return (
    <QueryClientProvider client={queryClient}>
      <HashRouter>
        <AuthProvider>
          <Root />
        </AuthProvider>
      </HashRouter>
    </QueryClientProvider>
  );
}
