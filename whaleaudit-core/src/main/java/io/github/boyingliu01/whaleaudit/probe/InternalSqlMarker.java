package io.github.boyingliu01.whaleaudit.probe;

/**
 * 内部 SQL 标记：探测查询（版本查询等）执行时设置 ThreadLocal 标志，
 * 预留给 WhaleAuditFilter 判断"当前 SQL 是本组件发出的探测 SQL"，跳过审计。
 */
public final class InternalSqlMarker {

    private static final ThreadLocal<Boolean> MARK = new ThreadLocal<Boolean>() {
        @Override
        protected Boolean initialValue() {
            return Boolean.FALSE;
        }
    };

    private InternalSqlMarker() {
    }

    public static void mark() {
        MARK.set(Boolean.TRUE);
    }

    public static void clear() {
        MARK.set(Boolean.FALSE);
    }

    public static boolean isInternalSql() {
        return MARK.get();
    }
}
