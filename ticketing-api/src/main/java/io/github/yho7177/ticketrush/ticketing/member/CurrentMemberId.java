package io.github.yho7177.ticketrush.ticketing.member;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * X-Member-Id 헤더의 회원 id를 주입한다. 인증은 범위 밖이라 헤더를 그대로 믿는다.
 */
@Target(ElementType.PARAMETER)
@Retention(RetentionPolicy.RUNTIME)
public @interface CurrentMemberId {
}
