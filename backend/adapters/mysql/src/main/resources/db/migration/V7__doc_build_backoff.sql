-- 发布构建失败退避（P2-06/09-B22）：失败后未超上限的发布回 QUEUED 并延迟下次认领，不阻塞其他站点。
ALTER TABLE doc_release
  ADD COLUMN next_build_at DATETIME(6) NULL AFTER lease_until;
