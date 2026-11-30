/*
 * This file is part of Leaves (https://github.com/LeavesMC/Leaves)
 *
 * Leaves is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Leaves is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with Leaves. If not, see <https://www.gnu.org/licenses/>.
 */

package org.leavesmc.leaves.command;

import com.mojang.brigadier.builder.ArgumentBuilder;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import org.jetbrains.annotations.NotNull;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Stream;

public abstract class CommandNode {
    private static final Map<Class<? extends CommandNode>, String> class2NameMap = new HashMap<>();

    protected final String name;
    protected final List<CommandNode> children = new ArrayList<>();

    protected CommandNode(String name) {
        this.name = name;
        class2NameMap.put(getClass(), name);
    }

    @SafeVarargs
    protected final void children(Supplier<? extends CommandNode>... childrenClasses) {
        this.children.addAll(Stream.of(childrenClasses).map(Supplier::get).toList());
    }

    protected final void children(CommandNode... childrenClasses) {
        this.children.addAll(List.of(childrenClasses));
    }

    protected abstract ArgumentBuilder<CommandSourceStack, ?> compileBase();

    protected boolean execute(CommandContext context) throws CommandSyntaxException {
        return true;
    }

    public boolean requires(CommandSourceStack source) {
        return true;
    }

    public String getName() {
        return this.name;
    }

    protected ArgumentBuilder<CommandSourceStack, ?> compile() {
        final ArgumentBuilder<CommandSourceStack, ?> builder = this.compileBase();
        this.attach(builder);
        return builder;
    }

    /**
     * 装配 {@code requires}、子节点与执行入口（不包含字面量本身）。
     *
     * <p>从 {@link #compile()} 抽出，以便根命令的别名注册复用同一套装配逻辑
     * （见 {@link RootNode#register()}）—— 别名树与本名树必须共享完全一致的
     * 权限校验、Tab 补全与执行入口，否则同一个子命令会因入口不同而产生行为差异。</p>
     *
     * <p>所有方法都直接修改并返回传入的 builder，因此返回值可以安全忽略。</p>
     */
    protected final void attach(final ArgumentBuilder<CommandSourceStack, ?> base) {
        base.requires(this::requires);

        for (CommandNode child : children) {
            base.then(child.compile());
        }

        if (canExecute()) {
            base.executes(mojangCtx -> {
                CommandContext ctx = new CommandContext(mojangCtx);
                return execute(ctx) ? 1 : 0;
            });
        }
    }

    /**
     * 本命令树注册时额外生效的<b>根命令别名</b>。
     *
     * <p>默认无别名。{@link RootNode#register()} 会为每个别名编译并注册一棵等价的
     * 命令树（共享本名树的全部子节点与执行入口），因此 {@code /pld list} 与
     * {@code /pluginid list} 完全等价。只有根节点覆写才有意义。</p>
     */
    public List<String> aliases() {
        return List.of();
    }

    protected boolean canExecute() {
        return isMethodOverridden("execute", CommandNode.class);
    }

    protected boolean isMethodOverridden(String methodName, @NotNull Class<?> baseClass) {
        for (Method method : getClass().getDeclaredMethods()) {
            if (method.getName().equals(methodName)) {
                return method.getDeclaringClass() != baseClass;
            }
        }
        return false;
    }

    public static String getNameForNode(Class<? extends CommandNode> nodeClass) {
        return class2NameMap.get(nodeClass);
    }
}