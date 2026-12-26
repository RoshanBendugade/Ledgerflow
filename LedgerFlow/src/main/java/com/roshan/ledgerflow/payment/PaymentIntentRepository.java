
package com.roshan.ledgerflow.payment;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

// JpaRepository provides ready-made database operations
// for the PaymentIntent entity.
public interface PaymentIntentRepository
        extends JpaRepository<PaymentIntent, UUID> {

    // Spring Data JPA automatically provides:
    // save()
    // findById()
    // findAll()
    // deleteById()
    // existsById()
    // count()
}
