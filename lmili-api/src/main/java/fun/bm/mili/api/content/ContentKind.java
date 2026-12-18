package fun.bm.mili.api.content;

/**
 * 内容登记条目的种类（Mili start - fix：新增内容原生嵌入的类型基础）。
 *
 * <p>用于权威注册表下发与渲染协作：客户端按 kind 区分 id 的命名空间语义，
 * 避免把自定义物品与原版方块启发式混淆（例如 CraftEngine 自定义物品被误判为绊线钩）。</p>
 */
public enum ContentKind {
    /** 自定义方块。 */
    BLOCK,
    /** 自定义物品。 */
    ITEM,
    /** 自定义方块实体。 */
    BLOCK_ENTITY
}
