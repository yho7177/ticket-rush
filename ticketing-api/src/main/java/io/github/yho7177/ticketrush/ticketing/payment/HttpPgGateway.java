package io.github.yho7177.ticketrush.ticketing.payment;

import java.net.http.HttpClient;
import java.util.Map;
import java.util.Optional;

import io.github.yho7177.ticketrush.ticketing.config.TicketingProperties;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

/** mock-pg HTTP 클라이언트. readTimeout을 넘긴 승인은 Unknown이다. */
@Component
class HttpPgGateway implements PgGateway {

    private final RestClient client;

    HttpPgGateway(TicketingProperties properties) {
        TicketingProperties.Pg pg = properties.pg();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(pg.connectTimeout()).build());
        factory.setReadTimeout(pg.readTimeout());
        this.client = RestClient.builder().baseUrl(pg.baseUrl()).requestFactory(factory).build();
    }

    @Override
    public ApproveResult approve(long orderId, long amount) {
        try {
            return client.post().uri("/v1/payments")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("orderId", orderId, "amount", amount))
                    .exchange((request, response) -> {
                        HttpStatus status = HttpStatus.resolve(response.getStatusCode().value());
                        if (status == HttpStatus.OK) {
                            PgTransactionView tx = response.bodyTo(PgTransactionView.class);
                            return new ApproveResult.Approved(tx.pgTxId(), tx.approvedAt());
                        }
                        if (status == HttpStatus.PAYMENT_REQUIRED) {
                            return new ApproveResult.Declined("PG 거절");
                        }
                        if (status == HttpStatus.CONFLICT) {
                            return new ApproveResult.Duplicate();
                        }
                        return new ApproveResult.Unknown("PG 응답 " + response.getStatusCode().value());
                    });
        } catch (ResourceAccessException e) {
            return new ApproveResult.Unknown(e.getMessage());
        }
    }

    @Override
    public Optional<PgTransactionView> find(long orderId) {
        try {
            return client.get().uri("/v1/payments?orderId={orderId}", orderId)
                    .exchange((request, response) -> {
                        if (response.getStatusCode().value() == 404) {
                            return Optional.<PgTransactionView>empty();
                        }
                        if (response.getStatusCode().is2xxSuccessful()) {
                            return Optional.ofNullable(response.bodyTo(PgTransactionView.class));
                        }
                        throw new PgUnavailableException("PG 조회 응답 " + response.getStatusCode().value(), null);
                    });
        } catch (ResourceAccessException e) {
            throw new PgUnavailableException("PG 조회 실패: " + e.getMessage(), e);
        }
    }

    @Override
    public CancelResult cancel(String pgTxId) {
        try {
            return client.post().uri("/v1/payments/{pgTxId}/cancel", pgTxId)
                    .exchange((request, response) -> {
                        if (response.getStatusCode().is2xxSuccessful()) {
                            PgTransactionView tx = response.bodyTo(PgTransactionView.class);
                            return new CancelResult(tx.cancelTxId(), tx.cancelledAt());
                        }
                        if (response.getStatusCode().is4xxClientError()) {
                            throw new PgRejectedException("PG 취소 거절 " + response.getStatusCode().value());
                        }
                        throw new PgUnavailableException("PG 취소 응답 " + response.getStatusCode().value(), null);
                    });
        } catch (ResourceAccessException e) {
            throw new PgUnavailableException("PG 취소 실패: " + e.getMessage(), e);
        }
    }
}
