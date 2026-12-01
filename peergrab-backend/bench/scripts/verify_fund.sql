-- S4 资金专项校验：四条不变式，全部 PASS 才算通过
--
-- 与 verify_run.sql 的分工：verify_run 校验抢单侧（名额守恒、幂等），
-- 本脚本校验资金侧。两者都要过。

-- ① L1 借贷平衡：复式记账的根本不变式，全局必须为 0
SELECT '① L1 借贷平衡' AS 校验项,
       COALESCE(SUM(CASE WHEN direction = 'DEBIT'  THEN amount ELSE 0 END), 0) AS 借方,
       COALESCE(SUM(CASE WHEN direction = 'CREDIT' THEN amount ELSE 0 END), 0) AS 贷方,
       IF(COALESCE(SUM(CASE WHEN direction = 'DEBIT'  THEN amount ELSE -amount END), 0) = 0,
          'PASS', 'FAIL') AS 结果
FROM wallet_ledger;

-- ② L2 系统户快照一致：available+frozen 必须等于流水净额
--    只校验系统户，用户账户的初始余额由 seed 直接给、无对应流水
SELECT '② L2 系统户快照' AS 校验项, a.owner_type AS 账户,
       a.available + a.frozen AS 快照,
       IFNULL((SELECT SUM(CASE WHEN l.direction = 'CREDIT' THEN l.amount ELSE -l.amount END)
                 FROM wallet_ledger l WHERE l.account_id = a.id), 0) AS 流水净额,
       IF(a.available + a.frozen =
          IFNULL((SELECT SUM(CASE WHEN l.direction = 'CREDIT' THEN l.amount ELSE -l.amount END)
                    FROM wallet_ledger l WHERE l.account_id = a.id), 0),
          'PASS', 'FAIL') AS 结果
FROM wallet_account a WHERE a.owner_type IN ('ESCROW', 'COMMISSION');

-- ③ L3 托管闭环：普通结算与 SPLIT 分别核对业务号、账户、金额及裁决记录。
SELECT '③ L3 托管闭环' AS 校验项, COUNT(*) AS 异常条数,
       IF(COUNT(*) = 0, 'PASS', 'FAIL') AS 结果
FROM (
-- BEGIN ESCROW_CLOSURE_QUERY
SELECT e.errand_id, e.status AS escrow_status,
       'RELEASED 结算流水、账户或裁决金额不一致' AS reason
  FROM escrow_order e
  LEFT JOIN errand r ON r.id = e.errand_id
  LEFT JOIN arbitration_record s ON s.errand_id = e.errand_id AND s.favor = 'SPLIT'
 WHERE e.status = 'RELEASED'
   AND (r.id IS NULL OR r.status <> 'SETTLED'
        OR (s.id IS NOT NULL AND
            (s.biz_no <> CONCAT('arbitrate:', e.errand_id)
             OR s.runner_gross_cents <> s.runner_net_cents + s.commission_cents
             OR e.amount <> s.runner_gross_cents + s.publisher_refund_cents
             OR s.runner_net_cents <= 0 OR s.publisher_refund_cents <= 0
             OR s.commission_cents < 0))
        OR NOT EXISTS (
            SELECT 1
              FROM wallet_ledger l
              LEFT JOIN wallet_account w ON w.id = l.account_id
              LEFT JOIN wallet_account_archive a ON a.id = l.account_id
             WHERE l.biz_no = CASE WHEN s.id IS NULL THEN CONCAT('settle:', e.errand_id)
                                   ELSE CONCAT('arbitrate:', e.errand_id) END
            HAVING MIN(l.amount) > 0
               AND MIN(l.ref_type = 'SETTLE' AND l.ref_id = e.errand_id) = 1
               AND SUM(l.direction = 'DEBIT') = 1
               AND SUM(CASE WHEN l.direction = 'DEBIT' THEN l.amount ELSE 0 END) = e.amount
               AND SUM(CASE WHEN l.direction = 'CREDIT' THEN l.amount ELSE 0 END) = e.amount
               AND SUM(l.direction = 'CREDIT'
                       AND COALESCE(w.owner_type, a.owner_type) = 'USER'
                       AND COALESCE(w.owner_id, a.owner_id) = r.grabber_id) = 1
               AND (s.id IS NULL AND COUNT(*) IN (2, 3)
                    OR s.id IS NOT NULL AND COUNT(*) = 3 + (s.commission_cents > 0))
               AND SUM(CASE
                   WHEN l.direction = 'DEBIT'
                        AND COALESCE(w.owner_type, a.owner_type) = 'ESCROW'
                        AND (COALESCE(w.owner_id, a.owner_id) = e.errand_id
                             OR (COALESCE(w.owner_id, a.owner_id) = -1
                                 AND NOT EXISTS (SELECT 1 FROM wallet_account task_account
                                        WHERE task_account.owner_type = 'ESCROW'
                                          AND task_account.owner_id = e.errand_id)
                             AND NOT EXISTS (SELECT 1 FROM wallet_account_archive task_archive
                                              WHERE task_archive.owner_type = 'ESCROW'
                                                AND task_archive.owner_id = e.errand_id)))
                        AND l.amount = e.amount THEN 1
                   WHEN l.direction = 'CREDIT'
                        AND COALESCE(w.owner_type, a.owner_type) = 'USER'
                        AND COALESCE(w.owner_id, a.owner_id) = r.grabber_id
                        AND (s.id IS NULL OR l.amount = s.runner_net_cents) THEN 1
                   WHEN l.direction = 'CREDIT'
                        AND COALESCE(w.owner_type, a.owner_type) = 'COMMISSION'
                        AND (COALESCE(w.owner_id, a.owner_id) = e.errand_id
                             OR (COALESCE(w.owner_id, a.owner_id) = -2
                                 AND NOT EXISTS (SELECT 1 FROM wallet_account task_account
                                        WHERE task_account.owner_type = 'ESCROW'
                                          AND task_account.owner_id = e.errand_id)
                             AND NOT EXISTS (SELECT 1 FROM wallet_account_archive task_archive
                                              WHERE task_archive.owner_type = 'ESCROW'
                                                AND task_archive.owner_id = e.errand_id)))
                        AND (s.id IS NULL OR l.amount = s.commission_cents) THEN 1
                   WHEN s.id IS NOT NULL AND l.direction = 'CREDIT'
                        AND COALESCE(w.owner_type, a.owner_type) = 'USER'
                        AND COALESCE(w.owner_id, a.owner_id) = e.publisher_id
                        AND l.amount = s.publisher_refund_cents THEN 1
                   ELSE 0 END) = COUNT(*)
        ))
UNION ALL
SELECT e.errand_id, e.status, 'REFUNDED 缺少退款流水'
  FROM escrow_order e
 WHERE e.status = 'REFUNDED'
   AND NOT EXISTS (SELECT 1 FROM wallet_ledger l
                    WHERE l.biz_no = CONCAT('refund:', e.errand_id))
UNION ALL
SELECT e.errand_id, e.status, CONCAT('任务已', r.status, ' 但托管单仍 HELD')
  FROM escrow_order e JOIN errand r ON r.id = e.errand_id
 WHERE e.status = 'HELD' AND r.status IN ('SETTLED', 'REFUNDED', 'CANCELLED')
-- END ESCROW_CLOSURE_QUERY
) t;

-- ④ 普通结算为 2/3 条；SPLIT 为 3/4 条，具体账户和金额由 L3 严格核对。
SELECT '④ 结算幂等' AS 校验项, COUNT(*) AS 流水条数异常的任务数,
       IF(COUNT(*) = 0, 'PASS', 'FAIL') AS 结果
FROM (
  SELECT l.ref_id, COUNT(*) AS c
    FROM wallet_ledger l
    LEFT JOIN arbitration_record a ON a.errand_id = l.ref_id AND a.favor = 'SPLIT'
   WHERE l.ref_type = 'SETTLE'
   GROUP BY l.ref_id
  HAVING (MAX(a.id) IS NULL AND COUNT(*) NOT IN (2, 3))
      OR (MAX(a.id) IS NOT NULL AND COUNT(*) <> 3 + (MAX(a.commission_cents) > 0))
) t;

-- ⑤ 结算金额守恒：跑腿所得 + 佣金 必须等于托管额，一分不差
SELECT '⑤ 结算金额守恒' AS 校验项, COUNT(*) AS 不守恒的任务数,
       IF(COUNT(*) = 0, 'PASS', 'FAIL') AS 结果
FROM (
  SELECT l.ref_id,
         SUM(CASE WHEN l.direction = 'DEBIT'  THEN l.amount ELSE 0 END) AS 转出,
         SUM(CASE WHEN l.direction = 'CREDIT' THEN l.amount ELSE 0 END) AS 转入
    FROM wallet_ledger l WHERE l.ref_type = 'SETTLE'
   GROUP BY l.ref_id HAVING 转出 <> 转入
) t;
