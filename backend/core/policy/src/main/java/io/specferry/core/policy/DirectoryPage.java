package io.specferry.core.policy;

import java.util.List;
import java.util.Objects;

/**
 * 目录差量的一页。
 *
 * @param nextCursor 下一页游标；没有更多变更时为 null
 * @param changes    本页变更，不可变
 */
public record DirectoryPage(String nextCursor, List<DirectoryChange> changes) {

    public DirectoryPage {
        changes = List.copyOf(Objects.requireNonNull(changes, "changes must not be null"));
    }

    public boolean hasMore() {
        return nextCursor != null;
    }
}
