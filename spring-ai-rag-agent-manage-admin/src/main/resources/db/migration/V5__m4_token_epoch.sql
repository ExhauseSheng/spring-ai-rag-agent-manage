-- M4 安全审查修复：令牌版本号（token epoch）
-- 用途：角色变更 / 重置密码 / 停用等"凭据或权限失效事件"时，在同一事务内自增本列；
-- 登录签发的 JWT 携带 epoch claim，JwtAuthFilter 每请求比对当前值——
-- 旧令牌立即失效，且不依赖 Redis（kickAll 失败也无法让旧令牌复活）。
ALTER TABLE sys_user
  ADD COLUMN token_epoch BIGINT NOT NULL DEFAULT 0;