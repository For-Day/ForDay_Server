package com.example.ForDay.domain.user.entity;

import com.example.ForDay.domain.user.type.Role;
import com.example.ForDay.domain.user.type.SocialType;
import com.example.ForDay.global.common.mapped.BaseTimeEntity;
import jakarta.persistence.*;
import jakarta.validation.constraints.NotBlank;
import lombok.*;
import org.hibernate.validator.constraints.URL;

import java.time.LocalDateTime;

@Entity
@Table(
        name = "users",
        indexes = {
                @Index(name = "uk_users_nickname", columnList = "nickname", unique = true),
                @Index(name = "uk_users_social_id", columnList = "social_id", unique = true)
        }
)
@Getter
@NoArgsConstructor
@AllArgsConstructor
@Builder
@EqualsAndHashCode(of = "id", callSuper = false)
public class User extends BaseTimeEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "user_id", columnDefinition = "CHAR(36)")
    private String id;

    @Column(name = "email", length = 50)
    @Builder.Default
    private String email = null;

    @Column(name = "nickname", length = 50, unique = true)
    @Builder.Default
    private String nickname = null;

    @Enumerated(EnumType.STRING)
    @Column(name = "role", length = 20, nullable = false)
    private Role role;

    @Enumerated(EnumType.STRING)
    @Column(name = "social_type", length = 20, nullable = false)
    private SocialType socialType;

    @Column(name = "social_id", unique = true, nullable = false)
    private String socialId;

    @Column(name = "last_activity_at")
    @Builder.Default
    private LocalDateTime lastActivityAt = null; // 게스트용 마지막 활동일시 저장

    @Builder.Default
    private boolean onboardingCompleted = false;

    @Column(name = "profile_image_url")
    @Builder.Default
    private String profileImageUrl = null;

    /**
     * 쓰지 않는다(#435). 응답의 스티커 수는 {@code HobbyRepository#sumCurrentStickerNumByUserId}로 집계한다.
     * 예전에 올리던 값은 준영속 엔티티를 고치는 것이라 저장된 적이 없다. 컬럼 삭제는 별도 마이그레이션으로 한다.
     */
    @Builder.Default
    private Integer totalCollectedStickerCount = 0;

    /**
     * 쓰지 않는다(#435). 응답의 카드 수는 {@code HobbyCardRepository#countByUserId}로 센다.
     * 예전에 올리던 값은 준영속 엔티티를 고치는 것이라 저장된 적이 없다. 컬럼 삭제는 별도 마이그레이션으로 한다.
     */
    @Builder.Default
    private Integer hobbyCardCount = 0;

    @Builder.Default
    private boolean deleted = false;

    @Builder.Default
    private LocalDateTime deletedAt = null;

    @Builder.Default
    private boolean termsConsentCompleted = false;

    @Column(nullable = false)
    @Builder.Default
    private boolean isAppPushEnabled = false;

    @Column(nullable = false)
    @Builder.Default
    private boolean isRecordPushEnabled = false;

    // 게스트 마지막 활동일시 업데이트
    public void updateLastActivity() {
        this.lastActivityAt = LocalDateTime.now();
    }

    // 닉네임 변경
    public void changeNickname(String nickname) {
        this.nickname = nickname.trim();
    }

    public void completeOnboarding() {
        this.onboardingCompleted = true;
    }

    public void completeTermsConsent() {
        this.termsConsentCompleted = true;
    }

    public void updateProfileImage(String profileImageUrl) {
        this.profileImageUrl = profileImageUrl;
    }

    public void switchAccount(String email, Role role, SocialType socialType, String socialId) {
        this.email = email;
        this.role = role;
        this.socialType = socialType;
        this.socialId = socialId;
    }

    public void withdraw() {
        this.deleted = true;
        this.deletedAt = LocalDateTime.now();

        this.email = null;

        // 닉네임 유니크 해제 (재가입 시 중복 방지)
        if (this.nickname != null) {
            this.nickname = "WITHDRAWN_" + this.id.substring(0, 8);
        }

        if (this.socialId != null && !this.socialId.startsWith("withdrawn_")) {
            this.socialId = "withdrawn_" + this.socialId + this.id.substring(0, 8);
        }

        this.profileImageUrl = null;
    }

    public boolean isNicknameSet() {
        return this.nickname != null && !this.nickname.isBlank();
    }

    public static User createOauth(String socialId, String email, SocialType socialType) {
        return User.builder()
                .role(Role.USER)
                .email(email)
                .socialType(socialType)
                .socialId(socialId)
                .build();
    }

    public void updateAppPushEnabled(boolean active) {
        this.isAppPushEnabled = active;
    }

    public void updateRecordPushEnabled(boolean active) {
        this.isRecordPushEnabled = active;
    }
}
