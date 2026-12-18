package io.github.yho7177.ticketrush.ticketing.common;

import org.redisson.client.RedisException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(BusinessException.class)
    ResponseEntity<ErrorResponse> business(BusinessException e) {
        return respond(e.errorCode());
    }

    @ExceptionHandler({MethodArgumentNotValidException.class, HttpMessageNotReadableException.class})
    ResponseEntity<ErrorResponse> invalid(Exception e) {
        return respond(ErrorCode.INVALID_REQUEST);
    }

    /** Redis(Spring Data Redis, Redisson) 연결 실패는 503으로 답한다. */
    @ExceptionHandler({RedisConnectionFailureException.class, RedisSystemException.class, RedisException.class})
    ResponseEntity<ErrorResponse> redisDown(RuntimeException e) {
        log.warn("Redis 연결 실패: {}", e.getMessage());
        return respond(ErrorCode.STOCK_UNAVAILABLE);
    }

    private static ResponseEntity<ErrorResponse> respond(ErrorCode code) {
        return ResponseEntity.status(code.status()).body(ErrorResponse.of(code));
    }
}
