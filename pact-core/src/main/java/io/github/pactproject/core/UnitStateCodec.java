package io.github.pactproject.core;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import io.github.pactproject.core.api.Checkpoint;
import io.github.pactproject.core.api.StoredState;
import io.github.pactproject.spi.BackendException;
import io.github.pactproject.spi.StateType;

import java.util.Optional;

final class UnitStateCodec {
    private final JsonMapper mapper = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                    DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES,
                    DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .build();

    <S> Optional<S> read(String backendType, StateType<S> format, Checkpoint row) throws BackendException {
        if (row == null) return Optional.empty();
        var value = row.state();
        if (!backendType.equals(value.backendType()) || format.version() != value.version()) {
            throw new BackendException("Incompatible checkpoint backend type or schema version");
        }
        try {
            return Optional.of(mapper.readValue(value.json(), format.type()));
        } catch (JsonProcessingException | RuntimeException e) {
            // Parser messages may include fragments of the stored value.
            throw new BackendException("Invalid checkpoint JSON for schema " + format.version());
        }
    }

    <S> StoredState write(String backendType, StateType<S> format, S value) throws BackendException {
        if (!format.type().isInstance(value)) throw new BackendException("Invalid unit state type");
        try {
            return new StoredState(backendType, format.version(), mapper.writeValueAsString(value));
        } catch (JsonProcessingException | RuntimeException e) {
            throw new BackendException("Cannot serialize checkpoint for schema " + format.version());
        }
    }
}
