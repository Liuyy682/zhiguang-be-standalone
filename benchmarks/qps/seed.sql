SET NAMES utf8mb4;

-- 1. 确定性生成 2,000 个用户 (id: 1..2000)
INSERT INTO users(id, nickname, avatar, bio, zg_id, tags_json)
SELECT n,
       CONCAT('压测用户', LPAD(n, 4, '0')),
       CONCAT('https://images.bench.invalid/avatars/', n, '.png'),
       CONCAT('关注后端架构与高并发实践的开发者 ', n),
       CONCAT('zg_', LPAD(n, 6, '0')),
       JSON_ARRAY(ELT((n % 8) + 1, 'Java', 'Redis', 'MySQL', 'Kafka', 'Elasticsearch', '微服务', '云原生', 'JVM'))
FROM (
  SELECT a.d + b.d * 10 + c.d * 100 + d.d * 1000 + 1 AS n
  FROM (SELECT 0 d UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9) a
  CROSS JOIN (SELECT 0 d UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9) b
  CROSS JOIN (SELECT 0 d UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9) c
  CROSS JOIN (SELECT 0 d UNION ALL SELECT 1) d
) user_nums;

-- 2. 确定性生成 100,000 篇已发布公开帖子 (id: 1000000000000000000..1000000000000099999)
INSERT INTO know_posts(
    id, tag_id, tags, title, description,
    content_url, content_object_key, creator_id,
    is_top, type, visible, img_urls, status, publish_time
)
SELECT 1000000000000000000 + n AS id,
       (n % 16) + 1 AS tag_id,
       JSON_ARRAY(
           ELT((n % 16) + 1,
               'Java', 'Spring Boot', 'Redis', 'MySQL',
               'Kafka', 'Elasticsearch', 'Docker', 'Kubernetes',
               '高并发', '分布式锁', '缓存一致性', 'JVM调优',
               '索引优化', '微服务', '向量检索', '分片位图'),
           ELT((FLOOR(n / 16) % 10) + 1,
               '架构设计', '性能压测', '最佳实践', '源码剖析', '生产复盘',
               '原理详解', '避坑指南', '调优实战', '容量规划', '高可用')
       ) AS tags,
       CONCAT(
           ELT((n % 16) + 1,
               'Java', 'Spring Boot', 'Redis', 'MySQL',
               'Kafka', 'Elasticsearch', 'Docker', 'Kubernetes',
               '高并发', '分布式锁', '缓存一致性', 'JVM调优',
               '索引优化', '微服务', '向量检索', '分片位图'),
           ' ',
           ELT((FLOOR(n / 16) % 10) + 1,
               '架构设计', '性能压测', '最佳实践', '源码剖析', '生产复盘',
               '原理详解', '避坑指南', '调优实战', '容量规划', '高可用'),
           ' 第', LPAD(n, 5, '0'), '篇'
       ) AS title,
       LEFT(CONCAT(
           '围绕',
           ELT((n % 16) + 1,
               'Java', 'Spring Boot', 'Redis', 'MySQL',
               'Kafka', 'Elasticsearch', 'Docker', 'Kubernetes',
               '高并发', '分布式锁', '缓存一致性', 'JVM调优',
               '索引优化', '微服务', '向量检索', '分片位图'),
           '开展',
           ELT((FLOOR(n / 16) % 10) + 1,
               '架构设计', '性能压测', '最佳实践', '源码剖析', '生产复盘',
               '原理详解', '避坑指南', '调优实战', '容量规划', '高可用'),
           '，记录核心指标与落地经验'
       ), 45) AS description,
       CONCAT('https://images.bench.invalid/posts/', 1000000000000000000 + n, '/content.txt') AS content_url,
       CONCAT('posts/', 1000000000000000000 + n, '/content.txt') AS content_object_key,
       (n % 2000) + 1 AS creator_id,
       0 AS is_top,
       'image_text' AS type,
       'public' AS visible,
       JSON_ARRAY(CONCAT('https://images.bench.invalid/covers/', (n % 20) + 1, '.png')) AS img_urls,
       'published' AS status,
       TIMESTAMP('2025-01-01 00:00:00') + INTERVAL n SECOND AS publish_time
FROM (
  SELECT a.d + b.d * 10 + c.d * 100 + d.d * 1000 + e.d * 10000 AS n
  FROM (SELECT 0 d UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9) a
  CROSS JOIN (SELECT 0 d UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9) b
  CROSS JOIN (SELECT 0 d UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9) c
  CROSS JOIN (SELECT 0 d UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9) d
  CROSS JOIN (SELECT 0 d UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9) e
) numbers;

-- 3. 确定性生成 20,000 条初始关注/粉丝关系 (from: 1..500 -> to: 501..540)
INSERT INTO following(id, from_user_id, to_user_id, rel_status, created_at, updated_at)
SELECT u.uid * 1000 + t.tid AS id,
       u.uid AS from_user_id,
       500 + t.tid AS to_user_id,
       1 AS rel_status,
       TIMESTAMP('2025-02-01 00:00:00') + INTERVAL (u.uid * 40 + t.tid) SECOND AS created_at,
       TIMESTAMP('2025-02-01 00:00:00') + INTERVAL (u.uid * 40 + t.tid) SECOND AS updated_at
FROM (
  SELECT a.d + b.d * 10 + c.d * 100 + 1 AS uid
  FROM (SELECT 0 d UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9) a
  CROSS JOIN (SELECT 0 d UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9) b
  CROSS JOIN (SELECT 0 d UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4) c
) u
CROSS JOIN (
  SELECT a.d + b.d * 10 + 1 AS tid
  FROM (SELECT 0 d UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9) a
  CROSS JOIN (SELECT 0 d UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3) b
) t;

INSERT INTO follower(id, to_user_id, from_user_id, rel_status, created_at, updated_at)
SELECT id, to_user_id, from_user_id, rel_status, created_at, updated_at
FROM following;
