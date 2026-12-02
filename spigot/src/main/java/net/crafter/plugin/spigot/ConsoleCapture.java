package net.crafter.plugin.spigot;

import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Console sender that captures command output for the dashboard's live console ({@code console.exec}, #697).
 *
 * <ul>
 *   <li>Paper: {@code Server#createCommandSender(Consumer<Component>)}, a real console-level sender that vanilla
 *   commands accept; output is converted with Adventure's plain text serializer. Called via reflection (no compile
 *   dependency on the Paper API).</li>
 *   <li>Spigot: a proxy of the console sender that records {@code sendMessage}; plugin commands work, vanilla
 *   commands that need the real console may fail (the failure is reported as output).</li>
 * </ul>
 */
final class ConsoleCapture {
    private ConsoleCapture() {}

    static CommandSender sender(Consumer<String> output) {
        CommandSender paper = paperSender(output);
        return paper != null ? paper : proxySender(output);
    }

    private static CommandSender paperSender(Consumer<String> output) {
        try {
            Method create = Bukkit.getServer().getClass().getMethod("createCommandSender", Consumer.class);
            Class<?> serializerClass = Class.forName("net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer");
            Object serializer = serializerClass.getMethod("plainText").invoke(null);
            Method serialize = serializerClass.getMethod("serialize", Class.forName("net.kyori.adventure.text.Component"));
            Consumer<Object> feedback = component -> {
                try {
                    output.accept(String.valueOf(serialize.invoke(serializer, component)));
                } catch (ReflectiveOperationException | RuntimeException e) {
                    output.accept(String.valueOf(component));
                }
            };
            Object sender = create.invoke(Bukkit.getServer(), feedback);
            return sender instanceof CommandSender commandSender ? commandSender : null;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError notPaper) {
            return null;
        }
    }

    private static CommandSender proxySender(Consumer<String> output) {
        ConsoleCommandSender console = Bukkit.getConsoleSender();
        InvocationHandler handler = (proxy, method, args) -> {
            String name = method.getName();
            if (("sendMessage".equals(name) || "sendRawMessage".equals(name)) && args != null && args.length > 0) {
                Object last = args[args.length - 1];
                if (last instanceof String text && (args.length == 1 || args[0] == null || args[0] instanceof UUID)) {
                    output.accept(text);
                    return null;
                }
                if (last instanceof String[] texts && (args.length == 1 || args[0] == null || args[0] instanceof UUID)) {
                    for (String text : texts) output.accept(text);
                    return null;
                }
            }
            try {
                return method.invoke(console, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        };
        return (CommandSender) Proxy.newProxyInstance(ConsoleCapture.class.getClassLoader(),
                new Class<?>[]{ConsoleCommandSender.class}, handler);
    }
}
