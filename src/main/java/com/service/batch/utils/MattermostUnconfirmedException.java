package com.service.batch.utils;

/** The request may already have created a post. Do not blindly retry it. */
public final class MattermostUnconfirmedException extends RuntimeException {
    public MattermostUnconfirmedException() {
        super("Mattermost post could not be confirmed");
    }
}
