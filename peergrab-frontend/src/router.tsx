import { lazy } from 'react';
import { Navigate, Route, Routes, useParams } from 'react-router-dom';
import { RequireRole } from './components/Guards';

import Square from './pages/Square';
const Detail = lazy(() => import('./pages/Detail'));
const Publish = lazy(() => import('./pages/Publish'));
const Mine = lazy(() => import('./pages/Mine'));
const Wallet = lazy(() => import('./pages/Wallet'));
const Notifications = lazy(() => import('./pages/Notifications'));
const Credit = lazy(() => import('./pages/Credit'));
const Verifications = lazy(() => import('./pages/Verifications'));
const UserProfile = lazy(() => import('./pages/UserProfile'));
const AdminLayout = lazy(() => import('./pages/Admin').then((module) => ({ default: module.AdminLayout })));
const AdminVerifications = lazy(() => import('./pages/Admin').then((module) => ({ default: module.AdminVerifications })));
const AdminWithdrawals = lazy(() => import('./pages/Admin').then((module) => ({ default: module.AdminWithdrawals })));
const AdminDisputes = lazy(() => import('./pages/Admin').then((module) => ({ default: module.AdminDisputes })));
const AdminRecon = lazy(() => import('./pages/Admin').then((module) => ({ default: module.AdminRecon })));

function DetailRoute() {
  const { id = '' } = useParams();
  return <Detail errandId={id} />;
}

function ProfileRoute() {
  const { id = '' } = useParams();
  return <UserProfile userId={id} />;
}

/**
 * 路由表（HashRouter）：/admin/* 走 ADMIN 角色守卫，
 * /publish、/verifications 要求普通用户（仲裁员不参与交易）。
 */
export default function AppRoutes() {
  return (
    <Routes>
      <Route path="/" element={<Navigate to="/square" replace />} />
      <Route path="/login" element={<Navigate to="/square" replace />} />
      <Route path="/register" element={<Navigate to="/square" replace />} />
      <Route path="/square" element={<Square />} />
      <Route path="/detail/:id" element={<DetailRoute />} />
      <Route
        path="/publish"
        element={
          <RequireRole anyOf={['USER']}>
            <Publish />
          </RequireRole>
        }
      />
      <Route path="/mine" element={<Mine />} />
      <Route path="/wallet" element={<Wallet />} />
      <Route path="/notifications" element={<Notifications />} />
      <Route path="/credit" element={<Credit />} />
      <Route
        path="/verifications"
        element={
          <RequireRole anyOf={['USER']}>
            <Verifications />
          </RequireRole>
        }
      />
      <Route path="/users/:id" element={<ProfileRoute />} />
      <Route
        path="/admin"
        element={
          <RequireRole anyOf={['ADMIN']}>
            <AdminLayout />
          </RequireRole>
        }
      >
        <Route index element={<Navigate to="/admin/verifications" replace />} />
        <Route path="verifications" element={<AdminVerifications />} />
        <Route path="withdrawals" element={<AdminWithdrawals />} />
        <Route path="disputes" element={<AdminDisputes />} />
        <Route path="recon" element={<AdminRecon />} />
      </Route>
      {/* 旧 hash 兼容与未知路由：一律回广场（原 ui_smoke 的 fallback 契约）。 */}
      <Route path="*" element={<Navigate to="/square" replace />} />
    </Routes>
  );
}
