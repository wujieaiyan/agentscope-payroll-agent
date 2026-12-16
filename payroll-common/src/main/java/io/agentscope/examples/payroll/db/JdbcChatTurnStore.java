package io.agentscope.examples.payroll.db;

import io.agentscope.examples.payroll.db.mapper.ChatMapper;
import io.agentscope.examples.payroll.db.mapper.ChatTurnMapper;
import io.agentscope.examples.payroll.db.mapper.ChatTurnMapper.TurnInsert;
import io.agentscope.examples.payroll.db.mapper.ChatTurnMapper.TurnRow;
import io.agentscope.examples.payroll.domain.ChatTurn;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 轮次表持久化。所有状态更新都带围栏令牌，避免旧持有者覆盖新持有者的结果。
 *
 * <p>语句边界在 {@link ChatTurnMapper}；需要多语句原子的 {@code createWithUserMessage}
 * 与 {@code nextFencing} 保留方法级事务，其余单语句方法不再额外包装。
 */
public class JdbcChatTurnStore {

    /** 未显式配置最长执行时长时的兜底值。 */
    private static final Duration DEFAULT_MAX_DURATION = Duration.ofMinutes(30);

    private final ChatMapper chatMapper;
    private final ChatTurnMapper turnMapper;

    public JdbcChatTurnStore(ChatMapper chatMapper, ChatTurnMapper turnMapper) {
        this.chatMapper = chatMapper;
        this.turnMapper = turnMapper;
    }

    /** 建轮次的结果：created=false 表示命中幂等键，turn 为已存在的轮次。 */
    public record CreateResult(ChatTurn turn, boolean created) {
    }

    public ChatTurn create(ChatTurn turn) {
        try {
            turnMapper.insertTurn(toInsert(turn, null));
            return turn;
        } catch (DataAccessException e) {
            throw new IllegalStateException("创建对话轮次失败：" + e.getMessage(), e);
        }
    }

    /**
     * 用户消息与轮次行同一事务写入：崩溃时要么都成功，要么都不留痕，避免「有消息无轮次」。
     *
     * <p>clientRequestId 非空时按（会话 + 请求键）去重：命中唯一索引说明其它请求已建过该轮次，
     * 删掉本次写入的用户消息后回放既有轮次，调用方据此续流而不是重复执行。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public CreateResult createWithUserMessage(
            String turnId,
            long sessionId,
            long userId,
            String message,
            String ownerNode,
            long fencingToken,
            Duration maxDuration,
            String clientRequestId) {
        LocalDateTime now = LocalDateTime.now();
        Duration limit =
                maxDuration == null || maxDuration.isNegative() || maxDuration.isZero()
                        ? DEFAULT_MAX_DURATION
                        : maxDuration;
        ChatMapper.MessageInsert messageInsert =
                new ChatMapper.MessageInsert(
                        sessionId,
                        JdbcChatStore.ROLE_USER,
                        message,
                        null,
                        null,
                        null,
                        null,
                        null,
                        now);
        try {
            // turn_id 唯一索引只标识终态助手消息；用户消息经 user_message_id 关联。
            chatMapper.insertMessage(messageInsert);
            long messageId = messageInsert.messageId();
            ChatTurn turn =
                    new ChatTurn(
                            turnId,
                            sessionId,
                            userId,
                            messageId,
                            0L,
                            ChatTurn.RUNNING,
                            ownerNode,
                            fencingToken,
                            0L,
                            null,
                            now,
                            now,
                            now,
                            now.plus(limit),
                            null);
            turnMapper.insertTurn(toInsert(turn, clientRequestId));
            chatMapper.touchSession(sessionId, now);
            return new CreateResult(turn, true);
        } catch (DataIntegrityViolationException e) {
            // 唯一索引冲突：另一请求已写过同请求键的轮次，删掉本次用户消息后回放既有轮次。
            if (clientRequestId != null) {
                chatMapper.deleteMessageById(messageInsert.messageId());
                ChatTurnMapper.TurnRow existing = turnMapper.findByRequestId(sessionId, clientRequestId);
                if (existing != null) {
                    return new CreateResult(toTurn(existing), false);
                }
            }
            throw new IllegalStateException("开启对话轮次失败：" + e.getMessage(), e);
        } catch (DataAccessException e) {
            throw new IllegalStateException("开启对话轮次失败：" + e.getMessage(), e);
        }
    }

    /** 按（会话 + 客户端请求键）查既有轮次，供幂等重试回放。 */
    public Optional<ChatTurn> findByRequestId(long sessionId, String clientRequestId) {
        if (clientRequestId == null || clientRequestId.isBlank()) {
            return Optional.empty();
        }
        try {
            ChatTurnMapper.TurnRow row = turnMapper.findByRequestId(sessionId, clientRequestId);
            return Optional.ofNullable(row).map(JdbcChatTurnStore::toTurn);
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询幂等轮次失败：" + e.getMessage(), e);
        }
    }

    public Optional<ChatTurn> find(String turnId) {
        if (turnId == null || turnId.isBlank()) {
            return Optional.empty();
        }
        try {
            ChatTurnMapper.TurnRow row = turnMapper.find(turnId);
            return Optional.ofNullable(row).map(JdbcChatTurnStore::toTurn);
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询对话轮次失败：" + e.getMessage(), e);
        }
    }

    public Optional<ChatTurn> findRunning(long sessionId) {
        try {
            ChatTurnMapper.TurnRow row = turnMapper.findRunning(sessionId);
            return Optional.ofNullable(row).map(JdbcChatTurnStore::toTurn);
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询进行中的轮次失败：" + e.getMessage(), e);
        }
    }

    public List<ChatTurn> recent(long sessionId, int limit) {
        try {
            return turnMapper.recent(sessionId, Math.max(1, limit)).stream()
                    .map(JdbcChatTurnStore::toTurn)
                    .toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询会话轮次失败：" + e.getMessage(), e);
        }
    }

    /**
     * 原子分配围栏令牌：每会话一行计数器，靠行锁自增，避免并发或 Redis 降级时拿到相同令牌。
     * 计数器缺失时以已有轮次的最大令牌为基准，保证跨版本升级后仍然单调。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public long nextFencing(long sessionId) {
        try {
            long floor = turnMapper.maxFencing(sessionId);
            long token;
            if (turnMapper.incrementFencing(sessionId, floor) == 0) {
                token = floor + 1;
                try {
                    turnMapper.insertFencing(sessionId, token);
                } catch (DataIntegrityViolationException conflict) {
                    // 另一实例刚插入计数器行：在它提交后的值上继续自增。
                    turnMapper.incrementFencing(sessionId, floor);
                    token = readFencingToken(sessionId);
                }
            } else {
                token = readFencingToken(sessionId);
            }
            return token;
        } catch (DataAccessException e) {
            throw new IllegalStateException("分配轮次围栏令牌失败：" + e.getMessage(), e);
        }
    }

    private long readFencingToken(long sessionId) {
        Long value = turnMapper.readFencing(sessionId);
        if (value == null) {
            throw new IllegalStateException("围栏计数器缺失：sessionId=" + sessionId);
        }
        return Math.max(1L, value);
    }

    /** 仅当轮次仍在运行且令牌匹配时更新事件序号。 */
    public boolean updateLastSeq(String turnId, long fencingToken, long seq) {
        try {
            return turnMapper.updateLastSeq(turnId, fencingToken, seq, LocalDateTime.now()) > 0;
        } catch (DataAccessException e) {
            throw new IllegalStateException("更新轮次事件序号失败：" + e.getMessage(), e);
        }
    }

    /** 结束轮次；返回 false 表示已被其它持有者接管或已结束。 */
    public boolean finish(
            String turnId,
            long fencingToken,
            String status,
            long assistantMessageId,
            String errorMessage) {
        try {
            return turnMapper.finish(
                            turnId,
                            fencingToken,
                            status,
                            assistantMessageId,
                            errorMessage,
                            LocalDateTime.now())
                    > 0;
        } catch (DataAccessException e) {
            throw new IllegalStateException("结束对话轮次失败：" + e.getMessage(), e);
        }
    }

    /** 执行端独立心跳：与事件写入解耦，慢模型不再被误判为失联。 */
    public boolean heartbeat(String turnId, long fencingToken) {
        try {
            return turnMapper.heartbeat(turnId, fencingToken, LocalDateTime.now()) > 0;
        } catch (DataAccessException e) {
            throw new IllegalStateException("更新轮次心跳失败：" + e.getMessage(), e);
        }
    }

    /** 心跳超时的运行中轮次；是否真正失联还需由调用方结合租约判断。 */
    public List<ChatTurn> findStaleRunning(Duration olderThan, int limit) {
        try {
            return turnMapper
                    .findStaleRunning(LocalDateTime.now().minus(olderThan), Math.max(1, limit))
                    .stream()
                    .map(JdbcChatTurnStore::toTurn)
                    .toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询失联轮次失败：" + e.getMessage(), e);
        }
    }

    /** 用户消息与轮次同事务后不再产生孤儿；此处兜底清理历史半写数据的异常轮次。 */
    public int expireOrphanedRunning(String reason) {
        try {
            return turnMapper.expireOrphanedRunning(reason, LocalDateTime.now());
        } catch (DataAccessException e) {
            throw new IllegalStateException("清理孤儿轮次失败：" + e.getMessage(), e);
        }
    }

    /** 节点崩溃后把长时间无心跳的运行中轮次标记为过期。 */
    public int expireStale(Duration olderThan, String reason) {
        LocalDateTime now = LocalDateTime.now();
        try {
            return turnMapper.expireStale(reason, now, now.minus(olderThan));
        } catch (DataAccessException e) {
            throw new IllegalStateException("清理过期轮次失败：" + e.getMessage(), e);
        }
    }

    /** 绝对截止时间已过的运行中轮次：执行节点整体失联时由扫描统一收尾。 */
    public int expireOverdueRunning(String reason) {
        try {
            return turnMapper.expireOverdueRunning(reason, LocalDateTime.now());
        } catch (DataAccessException e) {
            throw new IllegalStateException("清理超时轮次失败：" + e.getMessage(), e);
        }
    }

    public int cleanup(int retentionDays) {
        try {
            return turnMapper.cleanup(LocalDateTime.now().minusDays(Math.max(1, retentionDays)));
        } catch (DataAccessException e) {
            throw new IllegalStateException("清理历史轮次失败：" + e.getMessage(), e);
        }
    }

    private static TurnInsert toInsert(ChatTurn turn, String clientRequestId) {
        return new TurnInsert(
                turn.turnId(),
                turn.sessionId(),
                turn.userId(),
                turn.userMessageId(),
                turn.assistantMessageId(),
                turn.status(),
                turn.ownerNode(),
                turn.fencingToken(),
                turn.lastSeq(),
                turn.errorMessage(),
                turn.startedAt(),
                turn.updatedAt(),
                turn.heartbeatAt(),
                turn.deadlineAt(),
                turn.finishedAt(),
                clientRequestId);
    }

    private static ChatTurn toTurn(TurnRow row) {
        return new ChatTurn(
                row.turnId(),
                row.sessionId(),
                row.userId(),
                row.userMessageId(),
                row.assistantMessageId(),
                row.status(),
                row.ownerNode(),
                row.fencingToken(),
                row.lastSeq(),
                row.errorMessage(),
                row.startedAt(),
                row.updatedAt(),
                row.heartbeatAt(),
                row.deadlineAt(),
                row.finishedAt());
    }
}
