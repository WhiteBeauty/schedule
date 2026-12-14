package com.karyakina.schedule.service;

import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.support.StaticMethodMatcherPointcutAdvisor;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.Role;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.lang.reflect.Method;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

@Component
@Role(BeanDefinition.ROLE_INFRASTRUCTURE)
public final class ScheduleWriteLock extends StaticMethodMatcherPointcutAdvisor {

    @Target(ElementType.METHOD)
    @Retention(RetentionPolicy.RUNTIME)
    public @interface Guarded {}

    public static final class Busy extends IllegalStateException {
        Busy() {
            super("Расписание ещё обновляется. Повторите сохранение после завершения фоновой проверки.");
        }
    }

    private final ReentrantLock lock = new ReentrantLock(true);

    public ScheduleWriteLock() {
        setOrder(Ordered.HIGHEST_PRECEDENCE + 10);
        setAdvice((MethodInterceptor) invocation -> {
            acquire();
            try {
                return invocation.proceed();
            } finally {
                lock.unlock();
            }
        });
    }

    @Override
    public boolean matches(Method method, Class<?> targetClass) {
        return method.isAnnotationPresent(Guarded.class);
    }

    public <T> T runExclusive(Supplier<T> action) {
        acquire();
        try {
            return action.get();
        } finally {
            lock.unlock();
        }
    }

    private void acquire() {
        try {
            if (!lock.tryLock(20, TimeUnit.SECONDS)) {
                throw new Busy();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Ожидание изменения расписания прервано", e);
        }
    }
}
