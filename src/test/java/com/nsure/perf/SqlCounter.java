package com.nsure.perf;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;
import org.springframework.beans.factory.config.BeanPostProcessor;

/**
 * Counts every SQL statement the application sends (JPA and JdbcTemplate alike) by wrapping the DataSource, so a test
 * can measure how many queries one HTTP request costs. Test-only; nothing in production is wrapped.
 */
public final class SqlCounter implements BeanPostProcessor {

    private static final List<String> STATEMENTS = Collections.synchronizedList(new ArrayList<>());
    private static volatile boolean recording;

    public static void start() {
        STATEMENTS.clear();
        recording = true;
    }

    public static List<String> stop() {
        recording = false;
        synchronized (STATEMENTS) {
            return new ArrayList<>(STATEMENTS);
        }
    }

    /** The statements grouped by text, most repeated first: an N+1 shows as one text repeated per row. */
    public static Map<String, Integer> grouped(List<String> statements) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        statements.forEach(sql -> counts.merge(sql, 1, Integer::sum));
        Map<String, Integer> sorted = new LinkedHashMap<>();
        counts.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .forEach(e -> sorted.put(e.getKey(), e.getValue()));
        return sorted;
    }

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
        if (bean instanceof DataSource dataSource && !(bean instanceof Proxy)) {
            return Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {DataSource.class},
                    delegate(dataSource, (proxy, method, args) -> {
                        Object result = invoke(method, dataSource, args);
                        return result instanceof Connection connection ? connection(connection) : result;
                    }));
        }
        return bean;
    }

    private static Connection connection(Connection target) {
        return (Connection) Proxy.newProxyInstance(SqlCounter.class.getClassLoader(), new Class<?>[] {Connection.class},
                (proxy, method, args) -> {
                    String name = method.getName();
                    if (recording && args != null && args.length > 0 && args[0] instanceof String sql
                            && (name.equals("prepareStatement") || name.equals("prepareCall"))) {
                        STATEMENTS.add(sql);
                    } else if (recording && name.equals("createStatement")) {
                        STATEMENTS.add("<statement>");
                    }
                    if (name.equals("unwrap") && args[0] == Connection.class) {
                        return target;
                    }
                    return invoke(method, target, args);
                });
    }

    private static InvocationHandler delegate(Object target, InvocationHandler handler) {
        return (proxy, method, args) -> {
            if (method.getName().equals("unwrap") || method.getName().equals("isWrapperFor")) {
                return invoke(method, target, args);
            }
            return handler.invoke(proxy, method, args);
        };
    }

    private static Object invoke(java.lang.reflect.Method method, Object target, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException ex) {
            throw ex.getCause();
        }
    }
}
