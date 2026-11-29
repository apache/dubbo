/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.dubbo.qos.logging;

import org.apache.dubbo.common.logger.LoggerAdapter;
import org.apache.dubbo.common.logger.LoggerFactory;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;

/**
 * Only used by an explicit QoS operation. No backend class literals, static probing, provider
 * discovery, configuration reload, or new logging dependencies. All access failures are handled
 * by the control-plane manager, including linkage errors from incompatible application libraries.
 */
final class ReflectiveLoggerLevelAccess {
    private ReflectiveLoggerLevelAccess() {}

    static LoggerLevelAccess resolve(String name) throws Exception {
        LoggerAdapter adapter = currentAdapter();
        String type = adapter.getClass().getName();
        if (!type.equals("org.apache.dubbo.common.logger.slf4j.Slf4jLoggerAdapter")
                && !type.equals("org.apache.dubbo.common.logger.log4j2.Log4j2LoggerAdapter")) {
            throw new UnsupportedOperationException("Unsupported Dubbo logger adapter: " + type);
        }
        Object logger = nativeLogger(adapter, name);
        return forLogger(logger, () -> currentAdapter() == adapter && nativeLogger(adapter, name) == logger);
    }

    private static LoggerAdapter currentAdapter() throws Exception {
        return (LoggerAdapter) field(LoggerFactory.class, "loggerAdapter").get(null);
    }

    private static Object nativeLogger(LoggerAdapter adapter, String name) throws Exception {
        Object wrapper = adapter.getLogger(name);
        Object logger = field(wrapper.getClass(), "logger").get(wrapper);
        if (logger.getClass().getName().equals("org.apache.logging.slf4j.Log4jLogger")) {
            logger = field(logger.getClass(), "logger").get(logger);
        }
        return logger;
    }

    static LoggerLevelAccess forLogger(Object logger, Current current) throws Exception {
        if (logger.getClass().getName().equals("ch.qos.logback.classic.Logger")) {
            return new LogbackAccess(logger, current);
        }
        if (isType(logger.getClass(), "org.apache.logging.log4j.core.Logger")) {
            return new Log4j2Access(logger, current);
        }
        throw new UnsupportedOperationException(
                "Unsupported active logger: " + logger.getClass().getName());
    }

    private static boolean isType(Class<?> type, String name) {
        for (Class<?> candidate = type; candidate != null; candidate = candidate.getSuperclass()) {
            if (candidate.getName().equals(name)) {
                return true;
            }
        }
        return false;
    }

    private static Field field(Class<?> type, String name) throws Exception {
        for (Class<?> candidate = type; candidate != null; candidate = candidate.getSuperclass()) {
            try {
                Field field = candidate.getDeclaredField(name);
                field.setAccessible(true);
                return field;
            } catch (NoSuchFieldException ignored) {
                // A tested superclass may own the field.
            }
        }
        throw new NoSuchFieldException(type.getName() + "." + name);
    }

    private static String level(Object value) {
        return value == null ? "INHERITED" : value.toString();
    }

    private static void check(boolean condition) {
        if (!condition) {
            throw new IllegalStateException("Logger adapter, context or configuration changed");
        }
    }

    interface Current {
        boolean check() throws Exception;
    }

    private static final class LogbackAccess implements LoggerLevelAccess {
        private final Object logger;
        private final Object context;
        private final Current current;
        private final Field resets;
        private final Object generation;
        private final Method getLevel;
        private final Method effective;
        private final Method setLevel;
        private final Class<?> levelClass;
        private final Object original;

        LogbackAccess(Object logger, Current current) throws Exception {
            this.logger = logger;
            this.current = current;
            context = logger.getClass().getMethod("getLoggerContext").invoke(logger);
            // resetCount exists in the supported Logback families. If unavailable, decline
            // the operation before changing anything rather than guessing after a reload.
            resets = field(context.getClass(), "resetCount");
            generation = resets.get(context);
            levelClass = Class.forName(
                    "ch.qos.logback.classic.Level", false, logger.getClass().getClassLoader());
            getLevel = logger.getClass().getMethod("getLevel");
            effective = logger.getClass().getMethod("getEffectiveLevel");
            setLevel = logger.getClass().getMethod("setLevel", levelClass);
            original = getLevel.invoke(logger);
        }

        @Override
        public String backend() {
            return "LOGBACK";
        }

        @Override
        public String originalConfiguredLevel() {
            return level(original);
        }

        @Override
        public String configuredLevel() throws Exception {
            return level(getLevel.invoke(logger));
        }

        @Override
        public String effectiveLevel() throws Exception {
            return level(effective.invoke(logger));
        }

        @Override
        public boolean isCurrent() throws Exception {
            return current.check() && generation.equals(resets.get(context));
        }

        @Override
        public void setLevel(String level) throws Exception {
            check(isCurrent());
            Object value = level.equals("INHERITED")
                    ? null
                    : levelClass.getField(level).get(null);
            setLevel.invoke(logger, value);
        }

        @Override
        public void restore() throws Exception {
            check(isCurrent());
            setLevel.invoke(logger, original);
        }
    }

    private static final class Log4j2Access implements LoggerLevelAccess {
        private final Object logger;
        private final Object context;
        private final Object configuration;
        private final Current current;
        private final String name;
        private final Method getConfiguration;
        private final Method getLoggers;
        private final Method effective;
        private final Method update;
        private final Method setLevel;
        private final Method explicitLevel;
        private final Field explicitLevelFallback;
        private final Method add;
        private final Method remove;
        private final Constructor<?> constructor;
        private final Class<?> levelClass;
        private final Object originalConfig;
        private final Object originalLevel;
        private Object ownedConfig;

        Log4j2Access(Object logger, Current current) throws Exception {
            this.logger = logger;
            this.current = current;
            name = (String) logger.getClass().getMethod("getName").invoke(logger);
            context = logger.getClass().getMethod("getContext").invoke(logger);
            getConfiguration = context.getClass().getMethod("getConfiguration");
            configuration = getConfiguration.invoke(context);
            getLoggers = configuration.getClass().getMethod("getLoggers");
            effective = logger.getClass().getMethod("getLevel");
            update = context.getClass().getMethod("updateLoggers");
            ClassLoader loader = logger.getClass().getClassLoader();
            levelClass = Class.forName("org.apache.logging.log4j.Level", false, loader);
            Class<?> configClass = Class.forName("org.apache.logging.log4j.core.config.LoggerConfig", false, loader);
            constructor = configClass.getConstructor(String.class, levelClass, boolean.class);
            add = configuration.getClass().getMethod("addLogger", String.class, configClass);
            remove = configuration.getClass().getMethod("removeLogger", String.class);
            setLevel = configClass.getMethod("setLevel", levelClass);
            Method getter = null;
            Field fallback = null;
            try {
                getter = configClass.getMethod("getExplicitLevel");
            } catch (NoSuchMethodException ignored) {
                fallback = field(configClass, "level");
            }
            explicitLevel = getter;
            explicitLevelFallback = fallback;
            originalConfig = exactConfig();
            originalLevel = originalConfig == null ? null : explicit(originalConfig);
            ownedConfig = originalConfig;
        }

        private Object exactConfig() throws Exception {
            return ((Map<?, ?>) getLoggers.invoke(configuration)).get(name);
        }

        private Object explicit(Object config) throws Exception {
            return explicitLevel != null ? explicitLevel.invoke(config) : explicitLevelFallback.get(config);
        }

        @Override
        public String backend() {
            return "LOG4J2";
        }

        @Override
        public String originalConfiguredLevel() {
            return level(originalLevel);
        }

        @Override
        public String configuredLevel() throws Exception {
            Object config = exactConfig();
            return level(config == null ? null : explicit(config));
        }

        @Override
        public String effectiveLevel() throws Exception {
            return level(effective.invoke(logger));
        }

        @Override
        public boolean isCurrent() throws Exception {
            return current.check() && getConfiguration.invoke(context) == configuration && exactConfig() == ownedConfig;
        }

        @Override
        public void setLevel(String level) throws Exception {
            check(isCurrent());
            Object value = level.equals("INHERITED")
                    ? null
                    : levelClass.getField(level).get(null);
            if (ownedConfig == null) {
                // Publish ownership before addLogger: rollback can identify a partially added config.
                ownedConfig = constructor.newInstance(name, value, true);
                add.invoke(configuration, name, ownedConfig);
            } else {
                setLevel.invoke(ownedConfig, value);
            }
            update.invoke(context);
        }

        @Override
        public void restore() throws Exception {
            check(current.check() && getConfiguration.invoke(context) == configuration);
            Object actual = exactConfig();
            if (originalConfig == null) {
                check(actual == null || actual == ownedConfig);
                if (actual != null) {
                    remove.invoke(configuration, name);
                }
                ownedConfig = null;
            } else {
                check(actual == originalConfig);
                setLevel.invoke(originalConfig, originalLevel);
            }
            update.invoke(context);
        }
    }
}
