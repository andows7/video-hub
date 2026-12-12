package com.example.videohub.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.example.videohub.config.CategoryCacheProperties;
import com.example.videohub.config.RedisConfig;
import com.example.videohub.dto.CategoryNode;
import com.example.videohub.dto.CategorySaveRequest;
import com.example.videohub.entity.Category;
import com.example.videohub.exception.BusinessException;
import com.example.videohub.mapper.CategoryMapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

@Service
public class CategoryService {
    private static final Logger log = LoggerFactory.getLogger(CategoryService.class);
    private static final String TREE_KEY = "category:tree";
    private static final String LOCK_KEY = "category:tree:lock";
    private static final String CHILDREN_PREFIX = "category:children:";
    private static final DefaultRedisScript<Long> UNLOCK = new DefaultRedisScript<>(
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class);

    private final CategoryMapper categoryMapper;
    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;
    private final CategoryCacheProperties properties;

    public CategoryService(CategoryMapper categoryMapper, StringRedisTemplate redisTemplate,
                           ObjectMapper objectMapper, CategoryCacheProperties properties) {
        this.categoryMapper = categoryMapper;
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
        this.properties = properties;
    }

    /**
     * 热路径只有一次 Redis GET + JSON 反序列化，避免请求期递归 SQL；小型分类树通常可稳定在 10ms 内。
     * 10ms 是同机房 Redis 的目标，必须用实际 P99 监控验证，不把理论值当 SLA 结果。
     */
    public List<CategoryNode> getTree() {
        try {
            String cached = redisTemplate.opsForValue().get(TREE_KEY);
            if (cached != null) return fromJson(cached);
            return rebuildWithMutex();
        } catch (RuntimeException ex) {
            log.warn("Redis unavailable; category tree falls back to one-query DB build", ex);
            return buildTreeOneQuery();
        }
    }

    /**
     * 面试展示版递归查询：每个父节点都查一次 DB，形成 N+1，节点越多 SQL 往返越多。
     * 仅作为 Redis 故障时的朴素兜底示例；正常回源使用 buildTreeOneQuery 一次查全量。
     */
    public List<CategoryNode> buildTreeRecursivelyFromDb(Long parentId) {
        List<Category> children = categoryMapper.selectList(Wrappers.<Category>lambdaQuery()
                .eq(Category::getParentId, parentId)
                .eq(Category::getStatus, 1)
                .orderByAsc(Category::getSort, Category::getId));
        return children.stream().map(category -> {
            CategoryNode node = toNode(category);
            node.setChildren(buildTreeRecursivelyFromDb(category.getId()));
            return node;
        }).toList();
    }

    public List<CategoryNode> buildTreeOneQuery() {
        List<Category> all = categoryMapper.selectList(Wrappers.<Category>lambdaQuery()
                .eq(Category::getStatus, 1)
                .orderByAsc(Category::getSort, Category::getId));
        Map<Long, CategoryNode> nodeMap = new HashMap<>(all.size());
        all.forEach(item -> nodeMap.put(item.getId(), toNode(item)));
        List<CategoryNode> roots = new ArrayList<>();
        for (Category item : all) {
            CategoryNode node = nodeMap.get(item.getId());
            CategoryNode parent = nodeMap.get(item.getParentId());
            if (item.getParentId() == 0 || parent == null) roots.add(node);
            else parent.getChildren().add(node);
        }
        sortTree(roots);
        return roots;
    }

    @Transactional
    public Long create(CategorySaveRequest request) {
        evictTreeCache();
        Category category = new Category();
        category.setParentId(request.parentId());
        category.setName(request.name());
        category.setSort(request.sort());
        category.setStatus(request.status());
        category.setLevel(resolveLevel(request.parentId()));
        categoryMapper.insert(category);
        invalidateAfterCommit(request.parentId());
        return category.getId();
    }

    @Transactional
    public void update(Long id, CategorySaveRequest request) {
        Category old = requireCategory(id);
        Long oldParentId = old.getParentId();
        evictTreeCache();
        old.setParentId(request.parentId());
        old.setName(request.name());
        old.setSort(request.sort());
        old.setStatus(request.status());
        old.setLevel(resolveLevel(request.parentId()));
        categoryMapper.updateById(old);
        invalidateAfterCommit(oldParentId, request.parentId());
    }

    @Transactional
    public void delete(Long id) {
        Category old = requireCategory(id);
        Long childCount = categoryMapper.selectCount(Wrappers.<Category>lambdaQuery()
                .eq(Category::getParentId, id));
        if (childCount > 0) {
            throw new BusinessException(HttpStatus.CONFLICT, "请先删除子分类");
        }
        evictTreeCache();
        categoryMapper.deleteById(id);
        invalidateAfterCommit(old.getParentId());
    }

    @EventListener(ApplicationReadyEvent.class)
    public void warmOnStartup() {
        try {
            if (Boolean.FALSE.equals(redisTemplate.hasKey(TREE_KEY))) rebuildWithMutex();
        } catch (RuntimeException ex) {
            log.warn("Category cache warm-up skipped", ex);
        }
    }

    public void evictTreeCache() {
        try {
            redisTemplate.delete(TREE_KEY);
        } catch (RuntimeException ex) {
            log.warn("Cannot evict category tree cache", ex);
        }
    }

    private List<CategoryNode> rebuildWithMutex() {
        String token = UUID.randomUUID().toString();
        Boolean locked = redisTemplate.opsForValue().setIfAbsent(LOCK_KEY, token, Duration.ofSeconds(10));
        if (Boolean.TRUE.equals(locked)) {
            try {
                List<CategoryNode> tree = buildTreeOneQuery();
                cacheTree(tree);
                return tree;
            } finally {
                redisTemplate.execute(UNLOCK, List.of(LOCK_KEY), token);
            }
        }
        // 击穿保护：等待持锁实例完成回填；短等待仍未命中则直接 DB 回源，保证可用性。
        for (int i = 0; i < 5; i++) {
            try { Thread.sleep(40); } catch (InterruptedException ex) { Thread.currentThread().interrupt(); break; }
            String cached = redisTemplate.opsForValue().get(TREE_KEY);
            if (cached != null) return fromJson(cached);
        }
        return buildTreeOneQuery();
    }

    private void cacheTree(List<CategoryNode> tree) {
        try {
            long jitter = ThreadLocalRandom.current().nextLong(properties.randomTtlMinutes() * 60L + 1);
            Duration ttl = Duration.ofHours(properties.ttlHours()).plusSeconds(jitter);
            String json = objectMapper.writeValueAsString(tree);
            // [] 也缓存，防止空库查询造成缓存穿透；随机 TTL 避免大量 key 同时雪崩。
            redisTemplate.opsForValue().set(TREE_KEY, json, ttl);
            Map<Long, List<CategoryNode>> children = new HashMap<>();
            collectChildren(tree, children);
            for (Map.Entry<Long, List<CategoryNode>> entry : children.entrySet()) {
                redisTemplate.opsForValue().set(CHILDREN_PREFIX + entry.getKey(),
                        objectMapper.writeValueAsString(entry.getValue()), ttl);
            }
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Cannot serialize category tree", ex);
        }
    }

    private void collectChildren(List<CategoryNode> nodes, Map<Long, List<CategoryNode>> result) {
        for (CategoryNode node : nodes) {
            List<CategoryNode> shallow = node.getChildren().stream().map(child -> {
                CategoryNode copy = new CategoryNode();
                copy.setId(child.getId()); copy.setParentId(child.getParentId()); copy.setName(child.getName());
                copy.setLevel(child.getLevel()); copy.setSort(child.getSort());
                return copy;
            }).toList();
            result.put(node.getId(), shallow);
            collectChildren(node.getChildren(), result);
        }
        result.putIfAbsent(0L, nodes);
    }

    private void invalidateAfterCommit(Long... parentIds) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() {
                evictRelatedKeys(parentIds, true);
                // 延迟双删覆盖并发读在 DB 提交前把旧值回填缓存的极小窗口。
                CompletableFuture.delayedExecutor(500, TimeUnit.MILLISECONDS).execute(() -> {
                    evictRelatedKeys(parentIds, false);
                });
            }
        });
    }

    private void evictRelatedKeys(Long[] parentIds, boolean publish) {
        try {
            evictTreeCache();
            for (Long parentId : parentIds) redisTemplate.delete(CHILDREN_PREFIX + parentId);
            if (publish) redisTemplate.convertAndSend(RedisConfig.CATEGORY_INVALIDATE_CHANNEL, "changed");
        } catch (RuntimeException ex) {
            // DB 已提交，缓存失效失败只能记录并依靠 TTL/后续广播修复，不能向客户端伪装成 DB 回滚。
            log.warn("Category committed but cache invalidation failed", ex);
        }
    }

    private int resolveLevel(Long parentId) {
        if (parentId == 0) return 1;
        Category parent = requireCategory(parentId);
        if (parent.getLevel() >= 3) throw new BusinessException(HttpStatus.BAD_REQUEST, "最多支持三级分类");
        return parent.getLevel() + 1;
    }

    private Category requireCategory(Long id) {
        Category category = categoryMapper.selectById(id);
        if (category == null) throw new BusinessException(HttpStatus.NOT_FOUND, "分类不存在");
        return category;
    }

    private CategoryNode toNode(Category category) {
        CategoryNode node = new CategoryNode();
        node.setId(category.getId()); node.setParentId(category.getParentId()); node.setName(category.getName());
        node.setLevel(category.getLevel()); node.setSort(category.getSort());
        return node;
    }

    private void sortTree(List<CategoryNode> nodes) {
        nodes.sort(Comparator.comparing(CategoryNode::getSort).thenComparing(CategoryNode::getId));
        nodes.forEach(node -> sortTree(node.getChildren()));
    }

    private List<CategoryNode> fromJson(String json) {
        try {
            return objectMapper.readValue(json, new TypeReference<>() {});
        } catch (JsonProcessingException ex) {
            redisTemplate.delete(TREE_KEY);
            throw new IllegalStateException("Invalid category cache", ex);
        }
    }
}
