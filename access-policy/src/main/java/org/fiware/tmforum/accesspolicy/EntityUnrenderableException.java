package org.fiware.tmforum.accesspolicy;

/** A governed entity that could not be rendered for the PDP; the message is the decision's reason. */
public class EntityUnrenderableException extends RuntimeException {

	public EntityUnrenderableException(String reason) {
		super(reason);
	}

	public EntityUnrenderableException(String reason, Throwable cause) {
		super(reason, cause);
	}
}
