-- ============================================================================
-- V182 expert_mailbox_suspension.hold_type：收发件箱「待答复」与「已挂起」同模式
--
-- 复用 expert_mailbox_suspension 复合主键 (username, expert_contact_id)：
-- - SUSPENDED：已挂起（既有行默认原样保留）
-- - AWAITING_REPLY：待答复（不进入待处理，不影响 expert_follow 跟进中/已提供，
--   我方回复成功时自动删除该类型行）
-- 清理此前短暂写入 expert_follow 的 AWAITING_REPLY 行，恢复 progress_status 三态。
-- ============================================================================
ALTER TABLE expert_mailbox_suspension
    ADD COLUMN hold_type VARCHAR(24) NOT NULL DEFAULT 'SUSPENDED'
    COMMENT 'SUSPENDED=已挂起；AWAITING_REPLY=待答复';

DELETE FROM expert_follow
 WHERE progress_status = 'AWAITING_REPLY';
