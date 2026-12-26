package com.roshan.ledgerflow.idempotency;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;


import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

@Service
public class IdempotencyService {

    private final IdempotencyRepository idempotencyRepository;
    private final ObjectMapper objectMapper;

    public IdempotencyService(
            IdempotencyRepository idempotencyRepository,
            ObjectMapper objectMapper
    ) {
        this.idempotencyRepository = idempotencyRepository;
        this.objectMapper = objectMapper;
    }

    @Transactional
    public <T> IdempotencyResult<T> execute(
            UUID merchantId,
            String idempotencyKey,
            String requestMethod,
            String requestPath,
            Object requestBody,
            int successStatus,
            Class<T> responseType,
            Supplier<T> operation
    ) {

        try {
            // Serialize the request DTO into a consistent JSON representation.
            String requestJson = objectMapper.writeValueAsString(requestBody);

            // Generate a SHA-256 hash of the serialized request.
            String requestHash = RequestHashUtil.sha256(requestJson);

            // Try to reserve this key for the current request.
            int inserted = idempotencyRepository.insertIfAbsent(
                    merchantId,
                    idempotencyKey,
                    requestMethod,
                    requestPath,
                    requestHash
            );

            // If the key already exists, check whether this is a retry.
            if (inserted == 0) {

                IdempotencyRecord existing =
                        idempotencyRepository.findByMerchantAndKey(
                                merchantId,
                                idempotencyKey
                        );

                // A key cannot be reused for a different request.
                boolean sameRequest =
                        Objects.equals(existing.requestMethod(), requestMethod)
                                && Objects.equals(existing.requestPath(), requestPath)
                                && Objects.equals(existing.requestHash(), requestHash);

                if (!sameRequest) {
                    throw new IdempotencyConflictException(
                            "Idempotency key was already used for a different request"
                    );
                }

                // Do not execute an operation while the original is incomplete.
                if (!"COMPLETED".equals(existing.status())) {
                    throw new IdempotencyConflictException(
                            "A request with this idempotency key is still in progress"
                    );
                }

                // Return the previously stored response.
                T savedResponse = objectMapper.readValue(
                        existing.responseBody(),
                        responseType
                );

                return new IdempotencyResult<>(
                        existing.responseStatus(),
                        savedResponse,
                        true
                );
            }

            // This is a new request. Execute the actual business operation.
            T response = operation.get();

            // Serialize the response so it can be replayed later.
            String responseJson = objectMapper.writeValueAsString(response);

            // Mark the key as completed and store the original response.
            int updated = idempotencyRepository.complete(
                    merchantId,
                    idempotencyKey,
                    successStatus,
                    responseJson
            );

            if (updated != 1) {
                throw new IllegalStateException(
                        "Could not complete idempotency record"
                );
            }

            return new IdempotencyResult<>(successStatus, response, false);

        } catch (JacksonException exception) {
            throw new IllegalStateException(
                    "Could not serialize or deserialize idempotency data",
                    exception
            );
        }
    }
}