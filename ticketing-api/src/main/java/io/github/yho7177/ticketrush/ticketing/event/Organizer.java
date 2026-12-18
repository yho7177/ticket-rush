package io.github.yho7177.ticketrush.ticketing.event;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "organizer")
public class Organizer {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private String name;

    @Column(precision = 5, scale = 4)
    private BigDecimal platformFeeRate;

    private LocalDateTime createdAt;

    protected Organizer() {
    }

    public Organizer(String name, BigDecimal platformFeeRate, LocalDateTime createdAt) {
        this.name = name;
        this.platformFeeRate = platformFeeRate;
        this.createdAt = createdAt;
    }

    public Long getId() {
        return id;
    }
}
