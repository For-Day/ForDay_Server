package com.example.ForDay.global.config;

import com.example.ForDay.domain.notification.repository.NotificationOutboxRepository;
import com.example.ForDay.global.config.querydsl.QuerydslConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import jakarta.persistence.EntityManager;
import jakarta.persistence.EntityManagerFactory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.data.jpa.repository.config.EnableJpaRepositories;
import org.springframework.orm.jpa.EntityManagerFactoryUtils;
import org.springframework.orm.jpa.EntityManagerHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #429 - 트랜잭션이 끝나면 DB 커넥션이 풀로 돌아가는지를 고정한다.
 *
 * <p>Spring이 JPA에 거는 기본 커넥션 처리 방식은 EntityManager가 닫힐 때까지 커넥션을 쥔다.
 * open-in-view가 켜져 있으면 EntityManager가 요청이 끝날 때까지 살아 있으므로, 서비스에서 LLM 호출을
 * 트랜잭션 밖으로 빼고 트랜잭션을 짧게 끊어도 커넥션은 응답이 나갈 때까지 풀에 안 돌아온다.
 * 트랜잭션만 분리했을 때 Hikari active 10 / pending 191이 그대로였던 원인이다.
 * {@code application.yml}의 {@code hibernate.connection.handling_mode}가 그것을 푸는데, 설정 한 줄이라
 * 누가 지워도 컴파일도 단위 테스트도 알아채지 못한다. 이 테스트가 그 한 줄을 지킨다.
 *
 * <p>open-in-view는 요청 범위 EntityManager를 스레드에 묶어 두는 것이므로 같은 상태를 직접 만든다.
 * 테스트 자체의 트랜잭션은 끈다({@code NOT_SUPPORTED}) - 켜 두면 테스트가 끝나야 트랜잭션이 끝난다.
 */
@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import(QuerydslConfig.class)
class HibernateConnectionHandlingTest {

    // 슬라이스 기본 설정은 앱 전체의 JPA 리포지토리를 스캔하는데, 커스텀 구현체는 서비스 빈을 요구해
    // 슬라이스에서는 만들 수 없다. 이 테스트는 리포지토리가 필요 없으니 가장 가벼운 패키지로 좁힌다.
    @TestConfiguration
    @EnableJpaRepositories(basePackageClasses = NotificationOutboxRepository.class)
    static class RepositoryScanConfig {
    }

    @Autowired
    private EntityManagerFactory entityManagerFactory;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    @DisplayName("open-in-view로 EntityManager가 열려 있어도, 트랜잭션이 끝나면 커넥션을 풀에 돌려준다")
    void 트랜잭션이_끝나면_커넥션을_돌려준다() throws Exception {
        HikariPoolMXBean pool = dataSource.unwrap(HikariDataSource.class).getHikariPoolMXBean();
        assertThat(pool.getActiveConnections()).as("시작 전에는 빌려 간 커넥션이 없다").isZero();

        // open-in-view와 같은 상태: 요청 범위 EntityManager가 스레드에 묶여 요청 내내 열려 있다
        EntityManager requestScoped = entityManagerFactory.createEntityManager();
        TransactionSynchronizationManager.bindResource(entityManagerFactory, new EntityManagerHolder(requestScoped));
        try {
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                requestScoped.createNativeQuery("select 1").getSingleResult();
                // 측정 도구가 맞는지: 트랜잭션 안에서는 커넥션을 쥐고 있어야 한다
                assertThat(pool.getActiveConnections()).as("트랜잭션 안").isEqualTo(1);
            });

            // 여기서 EntityManager는 아직 열려 있다(요청이 안 끝났다). LLM을 기다리는 시점이다.
            assertThat(requestScoped.isOpen()).isTrue();
            assertThat(pool.getActiveConnections())
                    .as("트랜잭션이 끝났으면 요청이 끝나지 않았어도 커넥션은 풀에 돌아와 있어야 한다")
                    .isZero();
        } finally {
            TransactionSynchronizationManager.unbindResource(entityManagerFactory);
            EntityManagerFactoryUtils.closeEntityManager(requestScoped);
        }
    }
}
