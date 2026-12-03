-- 会话绑定的智能体定义签名：用于检测智能体定义（技能/能力/模型/提示词）变更后的漂移。
ALTER TABLE chat_sessions ADD COLUMN agent_definition_sig VARCHAR(1024) NULL;
