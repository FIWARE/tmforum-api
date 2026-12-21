package org.fiware.tmforum.accesspolicy;

/** The ODRL action a decision is asked for: {@code read} gates visibility, {@code use} gates orders and quotes. */
public enum PolicyAction {
	READ("read"),
	USE("use");

	private final String value;

	PolicyAction(String value) {
		this.value = value;
	}

	/** The wire string, as written in a policy and sent to the PDP. */
	public String value() {
		return value;
	}
}
