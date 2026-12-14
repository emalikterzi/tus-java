package com.emtdev.tus.examples.customizations;

import com.emtdev.tus.core.context.AttributeKey;

/**
 * An authenticated caller. {@link ApiKeyInterceptor} puts it into the request attributes under
 * {@link #ATTRIBUTE}; every later customization point reads it from there.
 *
 * @param name       user name, also the owner stamped on uploads and the prefix of their ids
 * @param maxUpload  largest single upload this user may create
 * @param quota      bytes this user may store in total
 */
public record User(String name, long maxUpload, long quota) {

    /** Typed request attribute: set in {@code preHandle}, read everywhere after it. */
    public static final AttributeKey<User> ATTRIBUTE = AttributeKey.of("example.user", User.class);
}
