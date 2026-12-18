package io.github.yho7177.ticketrush.ticketing.common;

public record ErrorResponse(String code, String message) {

    static ErrorResponse of(ErrorCode errorCode) {
        return new ErrorResponse(errorCode.name(), errorCode.message());
    }
}
