import { useState, type FormEvent } from 'react';
import { Link, useNavigate } from 'react-router-dom';
import { useAuth } from '../auth/AuthProvider';
import { BizError } from '../api';
import { showToast } from '../utils/toast';
import UiIcon from '../components/UiIcon';

const CAMPUSES = [
  { id: 1, name: '主校区' },
  { id: 2, name: '东校区' },
  { id: 3, name: '南校区' },
];

/** 注册页：账号 + 展示名 + 校区；注册成功即自动登录（后端返回 token）。 */
export default function Register() {
  const { register } = useAuth();
  const navigate = useNavigate();
  const [username, setUsername] = useState('');
  const [displayName, setDisplayName] = useState('');
  const [password, setPassword] = useState('');
  const [campusId, setCampusId] = useState(1);
  const [error, setError] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState(false);

  const submit = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (submitting) return;
    if (!/^[a-zA-Z0-9_]{4,24}$/.test(username.trim())) {
      setError('账号需为 4–24 位字母、数字或下划线');
      return;
    }
    if (!displayName.trim()) {
      setError('请填写展示名称');
      return;
    }
    if (password.length < 6) {
      setError('密码至少 6 位');
      return;
    }
    setSubmitting(true);
    setError(null);
    try {
      await register({ username: username.trim(), password, displayName: displayName.trim(), campusId });
      showToast('success', '注册成功，欢迎加入 PeerGrab。');
      navigate('/square', { replace: true });
    } catch (cause) {
      setError(
        cause instanceof BizError
          ? `${cause.message}（${cause.code}）`
          : cause instanceof Error
            ? cause.message
            : '注册失败，请稍后重试',
      );
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <div className="login-page">
      <div className="login-layout">
        <section className="login-story" aria-label="PeerGrab 介绍">
          <div className="login-brand">
            <span className="brand-mark"><UiIcon name="zap" size={22} /></span>
            <div><strong>PeerGrab</strong><span>校园跑腿抢单市场</span></div>
          </div>
          <div className="login-story-content">
            <span className="story-kicker"><UiIcon name="sparkles" size={15} /> 加入校园互助网络</span>
            <h1>把每一次帮忙，<br /><em>变成可信任的交易。</em></h1>
            <p>注册后完成学生认证，即可发布任务、抢单履约，并在交易结束后互相评价。</p>
            <div className="story-benefits">
              <div><span className="story-benefit-icon"><UiIcon name="shield" size={18} /></span><strong>学生认证</strong><small>校园身份可核验</small></div>
              <div><span className="story-benefit-icon"><UiIcon name="wallet" size={18} /></span><strong>资金托管</strong><small>完成后再结算</small></div>
              <div><span className="story-benefit-icon"><UiIcon name="award" size={18} /></span><strong>信用积累</strong><small>好评提升排序</small></div>
            </div>
          </div>
          <div className="story-footer"><span className="story-online-dot" /> 在线演示环境已就绪 <span>·</span> 真实业务流程体验</div>
        </section>

        <section className="login-form-side">
          <div className="login-card">
            <div className="login-card-heading">
              <span className="eyebrow">创建账号</span>
              <h2>注册 PeerGrab</h2>
              <p>演示环境同样支持注册；注册后默认是普通用户。</p>
            </div>
            <form className="register-form" onSubmit={(event) => void submit(event)} data-testid="register-form">
              <div className="login-password-field">
                <label htmlFor="register-username">账号</label>
                <div className="password-input-wrap">
                  <UiIcon name="shield" size={18} />
                  <input id="register-username" data-testid="register-username" value={username}
                    autoComplete="username" placeholder="4–24 位字母/数字/下划线"
                    onChange={(event) => setUsername(event.target.value)} />
                </div>
              </div>
              <div className="login-password-field">
                <label htmlFor="register-display-name">展示名称</label>
                <div className="password-input-wrap">
                  <UiIcon name="sparkles" size={18} />
                  <input id="register-display-name" data-testid="register-display-name" value={displayName}
                    placeholder="例如：小林" onChange={(event) => setDisplayName(event.target.value)} />
                </div>
              </div>
              <div className="login-password-field">
                <label htmlFor="register-password">密码</label>
                <div className="password-input-wrap">
                  <UiIcon name="lock" size={18} />
                  <input id="register-password" data-testid="register-password" type="password" value={password}
                    autoComplete="new-password" placeholder="至少 6 位"
                    onChange={(event) => setPassword(event.target.value)} />
                </div>
              </div>
              <div className="login-password-field">
                <label htmlFor="register-campus">校区</label>
                <div className="password-input-wrap">
                  <UiIcon name="grid" size={18} />
                  <select id="register-campus" data-testid="register-campus" value={campusId}
                    onChange={(event) => setCampusId(Number(event.target.value))}>
                    {CAMPUSES.map((campus) => <option key={campus.id} value={campus.id}>{campus.name}</option>)}
                  </select>
                </div>
              </div>
              {error && <div className="banner warn" role="alert">{error}</div>}
              <button type="submit" className="btn btn-primary login-submit" disabled={submitting}
                data-testid="register-submit">
                {submitting ? '正在注册…' : '注册并登录'} <UiIcon name="arrowRight" size={18} />
              </button>
            </form>
            <p className="login-register-link">
              已有账号？<Link to="/login">返回登录</Link>
            </p>
          </div>
        </section>
      </div>
    </div>
  );
}
