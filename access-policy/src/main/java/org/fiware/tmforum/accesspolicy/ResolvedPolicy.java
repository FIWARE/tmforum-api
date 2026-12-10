package org.fiware.tmforum.accesspolicy;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One carried policy, forwarded to the PDP as {@code body}. {@code label} names it in decisions and the audit only:
 * a top-level {@code odrl:uid}, {@code uid}, {@code @id} or ODRL uid IRI holding a string, else the body's digest.
 */
public record ResolvedPolicy(String label, String location, Map<String, Object> body) {

	// literal keys, read in this order and never expanded: the label is a diagnostic, not a control input
	private static final List<String> LABEL_KEYS = List.of("odrl:uid", "uid", JsonLdKeys.ID,
			JsonLdKeys.ODRL_NAMESPACE + "uid");

	public ResolvedPolicy {
		body = Collections.unmodifiableMap(new LinkedHashMap<>(body));
	}

	/** {@code body}'s label as described on the record; {@code digest} is its {@link CanonicalJson#policyDigest}. */
	static String labelOf(Map<String, Object> body, String digest) {
		return LABEL_KEYS.stream()
				.map(body::get)
				.filter(String.class::isInstance)
				.map(String.class::cast)
				.findFirst()
				.orElse(digest);
	}
}
