package com.example.ForDay.support;

import org.mockito.Mockito;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * "이 호출이 트랜잭션 안에서 일어났는가"를 진짜 스프링 프록시로 확인하는 테스트 도구.
 *
 * <p>목(mock)만으로는 {@code @Transactional}이 실제로 걸리는지(프록시를 타는지, 같은 클래스 안 호출로
 * 무력화되지 않는지) 알 수 없다. 여기서는 DB 없이 아무 일도 하지 않는 트랜잭션 매니저를 두고
 * {@code @EnableTransactionManagement}를 켜서, 호출 시점에 {@link #inTransaction()}이 참인지를 본다.
 *
 * <p>{@code real}로 넘긴 클래스는 실제 빈으로, 그 생성자가 요구하는 나머지 타입은 목으로 등록한다.
 * 목 빈은 {@link AnnotationConfigApplicationContext#getBean(Class)}로 꺼내 동작을 지정한다.
 */
public final class TransactionProbe {

    private TransactionProbe() {
    }

    /** 지금 스레드가 실제 트랜잭션 안인가. */
    public static boolean inTransaction() {
        return TransactionSynchronizationManager.isActualTransactionActive();
    }

    public static AnnotationConfigApplicationContext contextOf(Class<?>... real) {
        return contextOf(Map.of(), real);
    }

    /** {@code @Value}로 읽는 설정이 있는 빈을 띄울 때 {@code properties}로 값을 준다. */
    public static AnnotationConfigApplicationContext contextOf(Map<String, Object> properties, Class<?>... real) {
        AnnotationConfigApplicationContext ctx = new AnnotationConfigApplicationContext();
        ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("probe", properties));
        ctx.register(TxConfig.class);
        ctx.register(real);

        List<Class<?>> mocked = new ArrayList<>();
        for (Class<?> type : real) {
            for (Constructor<?> constructor : type.getDeclaredConstructors()) {
                for (Class<?> parameter : constructor.getParameterTypes()) {
                    boolean isReal = Arrays.stream(real).anyMatch(parameter::isAssignableFrom);
                    if (!isReal && !mocked.contains(parameter)) {
                        mocked.add(parameter);
                        registerMock(ctx, parameter);
                    }
                }
            }
        }
        ctx.refresh();
        return ctx;
    }

    /**
     * 목은 싱글턴으로 직접 등록한다. 빈 정의로 등록하면 스프링이 목 인스턴스에도 {@code @Value} 주입과
     * 프록시 생성을 시도해, 목으로 만든 원본 클래스의 설정 값(예: {@code ai.max-call-limit})을 요구한다.
     */
    private static void registerMock(AnnotationConfigApplicationContext ctx, Class<?> type) {
        ctx.getBeanFactory().registerSingleton(type.getName(), Mockito.mock(type));
    }

    /**
     * {@code @Configuration}을 붙이지 않는다. 붙이면 {@code @SpringBootTest}의 컴포넌트 스캔이 이 클래스를
     * 테스트 컨텍스트마다 등록해, 아무 일도 안 하는 트랜잭션 매니저가 실제 매니저를 대신한다
     * (알림 통합 테스트가 "no transaction is in progress"로 깨졌다). {@code register()}로 직접 등록하는
     * 클래스는 {@code @Configuration}이 없어도 {@code @Bean}/{@code @Enable...}이 처리된다.
     */
    @EnableTransactionManagement
    static class TxConfig {
        @org.springframework.context.annotation.Bean
        PlatformTransactionManager transactionManager() {
            return new NoopTransactionManager();
        }
    }

    /** DB 없이 트랜잭션 경계만 흉내 낸다. 동기화 상태(활성 여부)는 부모 클래스가 관리한다. */
    static class NoopTransactionManager extends AbstractPlatformTransactionManager {
        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
        }
    }
}
