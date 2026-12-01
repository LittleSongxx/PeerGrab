import { useEffect, useState, type FormEvent } from 'react';
import { Link, useLocation, useNavigate } from 'react-router-dom';
import { useAuth } from '../auth/AuthProvider';
import { BizError } from '../api';
import { IDENTITIES, demoPasswordFor } from '../identity';
import { showToast } from '../utils/toast';
import UiIcon from '../components/UiIcon';

type Mode = 'demo' | 'account';

/**
 * 登录页：保留原有的「演示身份一键登录」契约（测试与演示视频都依赖它），
 * 另加账号/密码登录入口，配合注册页与 roles[] 角色体系。
 */
export default function Login() {
  const { login } = useAuth();
  const navigate = useNavigate();
  const location = useLocation();
  const from = (location.state as { from?: string } | null)?.from ?? '/square';

  const [mode, setMode] = useState<Mode>('demo');
  const [selectedId, setSelectedId] = useState<number>(1001);
  const [password, setPassword] = useState(() => demoPasswordFor(1001));
  const [username, setUsername] = useState('');
  const [showPassword, setShowPassword] = useState(false);
  const [loginError, setLoginError] = useState<string | null>(null);
  const [loggingIn, setLoggingIn] = useState(false);

  useEffect(() => {
    setPassword(demoPasswordFor(selectedId));
  }, [selectedId]);

  const submit = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    if (loggingIn) return;
    setLoggingIn(true);
    setLoginError(null);
    try {
      if (mode === 'demo') {
        if (!password) return;
        await login(selectedId, password);
      } else {
        if (!username.trim() || !password) {
          setLoginError('请输入账号与密码');
          return;
        }
        await login(username.trim(), password);
      }
      showToast('success', '登录成功，欢迎回到 PeerGrab。');
      navigate(from === '/login' ? '/square' : from, { replace: true });
    } catch (error) {
      setLoginError(
        error instanceof BizError
          ? `${error.message}（${error.code}）`
          : error instanceof Error
            ? error.message
            : '登录失败，请稍后重试',
      );
    } finally {
      setLoggingIn(false);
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
            <span className="story-kicker"><UiIcon name="sparkles" size={15} /> 校园生活，即刻响应</span>
            <h1>让每一件小事，<br /><em>都有人及时响应。</em></h1>
            <p>发布需求、找到伙伴、安心结算。让校园里值得信任的帮助，来得更快一些。</p>
            <div className="story-benefits">
              <div><span className="story-benefit-icon"><UiIcon name="zap" size={18} /></span><strong>快速匹配</strong><small>多个伙伴实时抢单</small></div>
              <div><span className="story-benefit-icon"><UiIcon name="shield" size={18} /></span><strong>交易安心</strong><small>悬赏资金先行托管</small></div>
              <div><span className="story-benefit-icon"><UiIcon name="activity" size={18} /></span><strong>进度清晰</strong><small>每一步都有记录</small></div>
            </div>
          </div>
          <div className="story-footer"><span className="story-online-dot" /> 在线演示环境已就绪 <span>·</span> 真实业务流程体验</div>
        </section>

        <section className="login-form-side">
          <div className="login-card">
            <div className="login-card-heading">
              <span className="eyebrow">欢迎使用</span>
              <h2>{mode === 'demo' ? '选择身份，进入工作台' : '账号密码登录'}</h2>
              <p>{mode === 'demo' ? '五种演示身份分别对应发单人、跑腿、仲裁员与平台管理员。' : '学生认证后可使用完整交易与评价能力。'}</p>
            </div>
            <div className="auth-mode-switch" role="tablist" aria-label="登录方式">
              <button type="button" role="tab" aria-selected={mode === 'demo'}
                className={mode === 'demo' ? 'active' : ''}
                onClick={() => { setMode('demo'); setLoginError(null); }}>
                演示身份
              </button>
              <button type="button" role="tab" aria-selected={mode === 'account'}
                className={mode === 'account' ? 'active' : ''}
                onClick={() => { setMode('account'); setLoginError(null); }}>
                账号密码
              </button>
            </div>
            <form onSubmit={(event) => void submit(event)} data-testid="login-form">
              {mode === 'demo' ? (
                <fieldset className="role-fieldset">
                  <legend>体验身份</legend>
                  <div className="role-grid">
                    {IDENTITIES.map((identity) => (
                      <button
                        key={identity.userId}
                        type="button"
                        className={`role-option${selectedId === identity.userId ? ' is-selected' : ''}`}
                        aria-pressed={selectedId === identity.userId}
                        data-testid={`identity-${identity.userId}`}
                        onClick={() => {
                          setSelectedId(identity.userId);
                          setPassword(demoPasswordFor(identity.userId));
                        }}
                      >
                        <span className={`role-avatar role-avatar-${identity.userId}`}>{identity.initials}</span>
                        <span className="role-option-copy"><strong>{identity.name}</strong><small>{identity.desc}</small></span>
                        <span className="role-option-check"><UiIcon name="check" size={14} /></span>
                      </button>
                    ))}
                  </div>
                </fieldset>
              ) : (
                <div className="login-password-field">
                  <label htmlFor="login-username">账号</label>
                  <div className="password-input-wrap">
                    <UiIcon name="shield" size={18} />
                    <input id="login-username" data-testid="login-username" value={username}
                      autoComplete="username" placeholder="注册时的账号，例如 runner2024"
                      onChange={(event) => setUsername(event.target.value)} />
                  </div>
                </div>
              )}

              <div className="login-password-field">
                <label htmlFor="demo-password">{mode === 'demo' ? '演示密码' : '密码'}</label>
                <div className="password-input-wrap">
                  <UiIcon name="lock" size={18} />
                  <input
                    id="demo-password"
                    type={showPassword ? 'text' : 'password'}
                    value={password}
                    autoComplete="current-password"
                    placeholder={mode === 'demo' ? '当前身份的演示密码' : '请输入密码'}
                    onChange={(event) => setPassword(event.target.value)}
                  />
                  <button
                    type="button"
                    className="password-visibility"
                    onClick={() => setShowPassword(!showPassword)}
                    aria-label={showPassword ? '隐藏密码' : '显示密码'}
                  >
                    {showPassword ? '隐藏' : '显示'}
                  </button>
                </div>
              </div>
              {loginError && <div className="banner warn" role="alert">{loginError}</div>}
              <button type="submit" className="btn btn-primary login-submit"
                disabled={loggingIn || !password} data-testid="login-submit">
                {loggingIn ? '正在进入…' : '进入工作台'} <UiIcon name="arrowRight" size={18} />
              </button>
            </form>
            <div className="login-hint">
              <UiIcon name="shield" size={15} /> 演示密码已按身份自动填写；所有金额均为演示数据。
            </div>
            <p className="login-register-link">
              还没有账号？<Link to="/register">注册新账号</Link>
            </p>
          </div>
        </section>
      </div>
    </div>
  );
}
