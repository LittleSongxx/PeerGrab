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
