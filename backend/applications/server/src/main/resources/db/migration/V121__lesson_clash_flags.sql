-- DEC-030 排课冲突留痕：跨校区通勤不足等非阻断冲突不拒绝保存，冲突码随课次落库，供课表标红与后续追溯。
-- 保存时按旧系统客户端口径剥离冲突资源（教师/教室不绑定），因此冲突码是唯一能解释“为什么这节课没有教师”的记录。
alter table teaching.lesson add column clash_flags varchar(200);

comment on column teaching.lesson.clash_flags is '分号分隔的冲突码（如 TEACHER_DISTANCE_CLASH;STUDENT_DISTANCE_CLASH），null 表示保存时无冲突';
-- teaching.occupied_lesson 是 SELECT * 生成的视图，列清单在建视图时就固化了；加列后必须重建，否则视图仍缺 clash_flags。
create or replace view teaching.occupied_lesson with (security_invoker=true) as
    select * from teaching.lesson where status<>'CANCELLED';