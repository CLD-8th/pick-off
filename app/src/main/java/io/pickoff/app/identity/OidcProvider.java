package io.pickoff.app.identity;

public enum OidcProvider {
    GOOGLE("google"), KAKAO("kakao");

    private final String registrationId;

    OidcProvider(String registrationId) {
        this.registrationId = registrationId;
    }

    public String registrationId() {
        return registrationId;
    }
}
