-- 发送认领令牌：并发发送只允许一个请求拿到令牌，令牌记录开始时间用于超时续发判定。
ALTER TABLE payroll_runs ADD COLUMN send_token VARCHAR(96) NULL;
ALTER TABLE payroll_runs ADD COLUMN send_started_at TIMESTAMP NULL;
CREATE INDEX idx_payroll_runs_send_token ON payroll_runs (send_token);
