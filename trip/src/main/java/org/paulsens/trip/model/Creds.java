package org.paulsens.trip.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.io.Serial;
import java.io.Serializable;
import java.util.Locale;
import lombok.Data;

@Data
public final class Creds implements Serializable {
    @Serial
    private static final long serialVersionUID = 1L; // Pinned: SerializationCompatibilityTest says when to bump.

    public static final String USER_PRIV = "user";
    private String email;
    private Person.Id userId;
    private String priv;
    private String pass;
    private Long   lastLogin;

    @JsonCreator
    public Creds(
            @JsonProperty("email") final String email,
            @JsonProperty("userId") final Person.Id userId,
            @JsonProperty("priv") final String priv,
            @JsonProperty("pass") final String pass,
            @JsonProperty("lastLogin") final Long lastLogin) {
        this.email = email.toLowerCase(Locale.ROOT);
        this.userId = userId;
        this.priv = priv;
        this.pass = pass;
        this.lastLogin = lastLogin;
    }

    public Creds(final String email, final Person.Id id, final String pass) {
        this(email.toLowerCase(Locale.ROOT), id, USER_PRIV, pass, null);
    }
}
