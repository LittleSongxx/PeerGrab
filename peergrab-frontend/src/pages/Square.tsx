import { useMemo, useRef, useState } from 'react';
import { useQueryClient } from '@tanstack/react-query';
import { newGrabRequestId } from '../grabRequests';
import { grabV2WithToken, issueDemoCredentials, revokeCredentials } from '../api';
import type { DemoCredentials, ErrandCard } from '../api';
import { useAuth } from '../auth/AuthProvider';
import { useErrandListQuery } from '../api/queries';
import { demoPasswordFor } from '../identity';
import { showToast } from '../utils/toast';
import ErrandCardView from '../components/ErrandCard';
import LoadingSkeleton from '../components/LoadingSkeleton';
import UiIcon from '../components/UiIcon';

interface GrabResultRow {
  label: string;
  ok: boolean;
  code: string;
  ms: number;
}

type Filter = 'all' | 'available';

/**
 * 任务广场：列表（TanStack Query 无限查询）+ 抢单按钮（后端 availableActions）
 * + 「双人同时抢单」小规模演示。WS 事件由全局同步层失效查询，不再手工合并数组。
 */
export default function Square() {
  const { roles } = useAuth();
  const queryClient = useQueryClient();
  const listQuery = useErrandListQuery(1);
  const isArbitrator = roles.includes('ARBITRATOR');

  const [query, setQuery] = useState('');
  const [filter, setFilter] = useState<Filter>('all');
  const [grabLog, setGrabLog] = useState<GrabResultRow[]>([]);
  const [grabbing, setGrabbing] = useState(false);
  const [runner2001Password, setRunner2001Password] = useState(() => demoPasswordFor(2001));
  const [runner2002Password, setRunner2002Password] = useState(() => demoPasswordFor(2002));
  const [expandedDemoId, setExpandedDemoId] = useState<string | null>(null);
  const targetRef = useRef<string | null>(null);

  const cards = useMemo<ErrandCard[]>(() => {
    const seen = new Set<string>();
    const merged: ErrandCard[] = [];
    for (const page of listQuery.data?.pages ?? []) {
      for (const card of page.items) {
        if (seen.has(card.id)) continue;
        seen.add(card.id);
        merged.push(card);
      }
    }
    return merged;
  }, [listQuery.data]);

  const loadError = listQuery.isError
    ? listQuery.error instanceof Error
      ? listQuery.error.message
      : '网络错误'
    : null;
  const loading = listQuery.isLoading;
  const loadingMore = listQuery.isFetchingNextPage;

  const availableCount = cards.filter((card) => card.availableActions.includes('GRAB')).length;
  const visibleCards = useMemo(() => {
    const keyword = query.trim().toLocaleLowerCase();
    return cards.filter((card) => {
      if (filter === 'available' && !card.availableActions.includes('GRAB')) return false;
      const buildings = `${card.pickupBuilding?.name ?? ''} ${card.deliveryBuilding?.name ?? ''}`;
      return !keyword || `${card.title} ${card.type} ${card.id} ${buildings}`.toLocaleLowerCase().includes(keyword);
    });
  }, [cards, filter, query]);

  const reload = () => {
    void queryClient.invalidateQueries({ queryKey: ['errands'] });
  };

  const loadMore = () => {
    if (listQuery.hasNextPage && !loadingMore) void listQuery.fetchNextPage();
  };

  /** 并发抢单演示：登录两个已授权的跑腿身份，同时向 v2 抢单端点发请求 */
  const spikeGrab = async (errand: ErrandCard) => {
    const errandId = errand.id;
    const expectedRound = errand.round;
    targetRef.current = errandId;
    setGrabbing(true);
    setGrabLog([]);
    const users = [2001, 2002];
    const passwords = [runner2001Password, runner2002Password];
    const credentials: DemoCredentials[] = [];
    try {
      for (let i = 0; i < users.length; i++) {
        credentials.push(await issueDemoCredentials(users[i], passwords[i]));
      }
      const startedAt = performance.now();
      const results = await Promise.all(
        credentials.map(async (credential, index) => {
          const start = performance.now();
          try {
            const http = await grabV2WithToken(credential.token, errandId, expectedRound, newGrabRequestId());
            const code = http.result?.code ?? `HTTP_${http.httpStatus}`;
            return {
              label: `跑腿 ${users[index]}`,
              ok: code === 'OK' && http.result?.data?.grabbed === true,
              code,
              ms: Math.round(performance.now() - start),
            };
          } catch {
            return { label: `跑腿 ${users[index]}`, ok: false, code: 'NETWORK', ms: 0 };
          }
        }),
      );
      setGrabLog(results.sort((a, b) => Number(b.ok) - Number(a.ok)));
      const winners = results.filter((result) => result.ok).length;
      if (winners === 1) {
        showToast('success', `并发演示完成：一人抢中，总耗时 ${Math.round(performance.now() - startedAt)} ms。`);
      } else {
        showToast('error', `两人中有 ${winners} 人抢单成功，请查看演示结果与任务状态。`);
      }
      reload();
    } catch (error) {
      showToast('error', `并发演示失败：${error instanceof Error ? error.message : '网络错误'}`);
    } finally {
      await Promise.all(credentials.map(revokeCredentials));
      setGrabbing(false);
    }
  };

  return (
    <div className="square-page" data-testid="square-page">
      <header className="page-intro square-intro">
        <div className="page-intro__copy">
          <span className="page-eyebrow">PEERGRAB MARKETPLACE</span>
          <h1>任务广场</h1>
          <p>看看校园里正在等待帮忙的事，找到适合自己的任务。</p>
        </div>
        <div className="page-intro__actions">
          <button type="button" className="btn btn-secondary" data-testid="square-refresh"
            onClick={reload} disabled={listQuery.isFetching}>
            <UiIcon name="refresh" size={16} /> {listQuery.isFetching ? '正在刷新…' : '刷新任务'}
          </button>
          {!isArbitrator && <a className="btn btn-primary" href="#/publish"><UiIcon name="plus" size={16} /> 发布任务</a>}
        </div>
      </header>

      <div className="square-overview" aria-label="当前任务概况">
        <div className="square-overview__item">
          <span className="square-overview__label">已加载任务</span>
          <strong>{cards.length}</strong>
          <span className="square-overview__hint">正在等待跑腿</span>
        </div>
        <div className="square-overview__item">
          <span className="square-overview__label">我可接单</span>
          <strong>{availableCount}</strong>
          <span className="square-overview__hint">可直接开始</span>
        </div>
        <div className="square-overview__note">
          <span className="square-overview__note-icon"><UiIcon name="zap" size={20} /></span>
          <div><strong>从身边的小事开始</strong><p>接单后按任务进度完成，报酬由平台托管。</p></div>
        </div>
      </div>

      {loadError && <div className="banner warn" role="alert">任务加载失败：{loadError}</div>}
      {targetRef.current && grabLog.length > 0 && (
        <div className="race-result section-card" role="status">
          <div className="race-result__head">
            <strong>双人抢单演示结果</strong>
            <a href={`#/detail/${targetRef.current}`}>查看任务详情 →</a>
          </div>
          {grabLog.map((result) => (
            <div key={result.label} className={`race-result__row ${result.ok ? 'is-success' : 'is-failed'}`}>
              <span>{result.label}</span>
              <strong>{result.ok ? '抢单成功' : result.code}</strong>
              <span>{result.ms} ms</span>
            </div>
          ))}
          <p>这是浏览器内的小规模演示；高并发数据请查看项目压测报告。</p>
        </div>
      )}

      <section className="square-list" aria-labelledby="square-list-title">
        <div className="section-heading square-list__heading">
          <div>
            <span className="section-heading__eyebrow">DISCOVER</span>
            <h2 id="square-list-title">发现任务</h2>
            <p>浏览当前开放的任务，点击卡片可查看完整进度。</p>
          </div>
          <span className="square-list__count">显示 {visibleCards.length} / 已加载 {cards.length} 项</span>
        </div>

        <div className="square-toolbar">
          <label className="square-search">
            <span className="square-search__icon" aria-hidden="true">⌕</span>
            <input type="search" data-testid="square-search" value={query}
              onChange={(event) => setQuery(event.target.value)}
              placeholder="搜索已加载任务" aria-label="搜索已加载任务标题或编号" />
          </label>
          <div className="square-filter" aria-label="任务筛选">
            <button type="button" className={filter === 'all' ? 'active' : ''}
              aria-pressed={filter === 'all'} onClick={() => setFilter('all')}>全部任务</button>
            <button type="button" className={filter === 'available' ? 'active' : ''}
              aria-pressed={filter === 'available'} onClick={() => setFilter('available')}>我可接单</button>
          </div>
        </div>
        <p className="square-toolbar__hint">
          搜索和筛选仅作用于已加载的任务{listQuery.hasNextPage ? '；可继续加载更多任务。' : '。'}
        </p>

        {loading && cards.length === 0 ? (
          <LoadingSkeleton variant="cards" rows={4} label="正在加载任务…" />
        ) : loadError && cards.length === 0 ? (
          <div className="empty-state square-empty">
            <h3>暂时无法加载任务</h3>
            <p>请检查连接后重试。</p>
            <button type="button" className="btn btn-secondary" onClick={reload}>重新加载</button>
          </div>
        ) : visibleCards.length === 0 ? (
          <div className="empty-state square-empty">
            <span className="empty-state__icon" aria-hidden="true">⌕</span>
            <h3>{cards.length === 0 ? '暂时没有开放任务' : '没有找到匹配的任务'}</h3>
            <p>{cards.length === 0
              ? (isArbitrator ? '仲裁员身份不参与发布任务。' : '发布第一条任务，让校园里的互助从这里开始。')
              : '试试其他关键词，或查看全部任务。'}</p>
            {cards.length === 0
              ? (!isArbitrator && <a className="btn btn-primary" href="#/publish"><UiIcon name="plus" size={16} /> 发布任务</a>)
              : <button type="button" className="btn btn-secondary" onClick={() => { setQuery(''); setFilter('all'); }}>清除筛选</button>}
          </div>
        ) : (
          <div className="card-grid square-grid" data-testid="square-list">
            {visibleCards.map((card) => (
              <div key={card.id} className="square-item">
                <ErrandCardView card={card} onChanged={reload} />
                {card.status === 'PUBLISHED' && (
                  <div className="race-demo">
                    <button type="button" className="race-demo__trigger"
                      aria-expanded={expandedDemoId === card.id}
                      onClick={() => { setExpandedDemoId(expandedDemoId === card.id ? null : card.id); setGrabLog([]); }}>
                      <span>体验双人同时抢单</span>
                      <span aria-hidden="true">{expandedDemoId === card.id ? '−' : '+'}</span>
                    </button>
                    {expandedDemoId === card.id && (
                      <div className="race-demo__content">
                        <p>两个演示跑腿身份的密码已自动填写，可直接发起并发抢单。</p>
                        <div className="race-demo__fields">
                          <label>跑腿 2001 密码
                            <input type="password" value={runner2001Password} autoComplete="off"
                              onChange={(event) => setRunner2001Password(event.target.value)} />
                          </label>
                          <label>跑腿 2002 密码
                            <input type="password" value={runner2002Password} autoComplete="off"
                              onChange={(event) => setRunner2002Password(event.target.value)} />
                          </label>
                        </div>
                        <button type="button" className="btn btn-secondary race-demo__submit"
                          disabled={grabbing || !runner2001Password || !runner2002Password}
                          onClick={() => void spikeGrab(card)}>
                          {grabbing && targetRef.current === card.id ? '正在发起请求…' : '开始并发演示'}
                        </button>
                      </div>
                    )}
                  </div>
                )}
              </div>
            ))}
          </div>
        )}
        {listQuery.hasNextPage && cards.length > 0 && (
          <div className="square-load-more">
            <button type="button" className="btn btn-secondary" onClick={loadMore} disabled={loadingMore}>
              {loadingMore ? '正在加载…' : '加载更多任务'}
            </button>
          </div>
        )}
      </section>
    </div>
  );
}
