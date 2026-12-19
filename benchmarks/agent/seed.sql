SET NAMES utf8mb4;
INSERT INTO users(id,nickname) VALUES (1,'作者'),(2,'读者甲'),(3,'读者乙');
INSERT INTO know_posts(id,title,creator_id,content_object_key,img_urls,status,publish_time)
VALUES (17,'周末路线',1,'posts/17/content.txt',JSON_ARRAY('https://images.bench.invalid/17.jpg'),'published',NOW());
INSERT INTO know_post_comments VALUES (21,17,2,'北门几点开门？',NOW()),(22,17,3,'打算从北门出发',NOW());
