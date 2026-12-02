-- P2：客户端幂等键。同一会话内相同请求键只建一条轮次，网络超时重试直接复用原轮次。
-- 历史轮次与未带键的请求保持 NULL；唯一索引对 NULL 不判重，兼容旧行为。
ALTER TABLE chat_turns ADD COLUMN client_request_id VARCHAR(128) NULL;
CREATE UNIQUE INDEX uk_chat_turns_request ON chat_turns (session_id, client_request_id);
