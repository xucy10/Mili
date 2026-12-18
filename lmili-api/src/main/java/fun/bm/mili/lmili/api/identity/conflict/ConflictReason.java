package fun.bm.mili.lmili.api.identity.conflict;

/**
 * Why an identity registration was rejected.
 *
 * <p>Per the V2 spec this is extensible: future signature and publisher-mismatch
 * checks should add values rather than overload the existing ones.</p>
 */
public enum ConflictReason {
    /** Two plugins registered the same id (regardless of version). */
    DUPLICATE_ID,
    /**
     * Mili start - fix（S-15）：相同 id + 相同版本，但来自<b>不同 Bukkit 插件实例</b>
     * （bukkitPluginName 不同）。同一实例的重复注册是热重载，应复用身份；
     * 不同实例必须拒绝，否则后注册者会静默拿到前者的 RuntimeContext / 配额。
     */
    INSTANCE_MISMATCH,
    /** Addon declared a parent id that does not match its id-derived parent. */
    INVALID_PARENT,
    /** {@code lmili.json} parsed but failed structural validation. */
    INVALID_METADATA,

    /** Future: signature subsystem reports a hash mismatch. Reserved. */
    SIGNATURE_MISMATCH,
    /** Future: declared publisher does not match the signed publisher. Reserved. */
    PUBLISHER_MISMATCH,

    /**
     * Mili start - fix：lmili.json 的 {@code conflicts} / {@code provides} 声明
     * 与当前已注册身份发生互斥（后进入者被自动禁用）。
     */
    DECLARED_CONFLICT
}