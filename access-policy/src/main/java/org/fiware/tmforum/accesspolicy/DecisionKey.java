package org.fiware.tmforum.accesspolicy;

import io.micronaut.core.annotation.Nullable;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * The cache key of one PDP decision: a hex SHA-256 over policy, action, subject and the sent scope, plus the resource
 * only when {@link ResourceConstraintDetector} flags the policy. Hex keeps identities out of the cache's key space; the
 * policy's label is left out, since its digest already identifies the body.
 */
public record DecisionKey(String value) {

	private static final String SCOPE = "scope";
	private static final String ACTION = "action";
	private static final String IDENTITY = "identity";
	private static final String FINGERPRINT = "fingerprint";
	private static final String POLICY = "policy";
	private static final String RESOURCE = "resource";

	private static final String RESOURCE_TYPE = "type";
	private static final String RESOURCE_ID = "id";
	private static final String RESOURCE_ENTITY = "entity";

	public DecisionKey {
		Objects.requireNonNull(value, "value");
	}

	/** Builds the key for one PDP request; {@code policy} must be JSON-shaped (maps, lists, scalars). */
	public static DecisionKey of(ResourceConstraintDetector detector, Map<String, Object> policy, String action,
			ValidationRequest.Resource resource, Subject subject, @Nullable String scope) {
		Objects.requireNonNull(subject, "subject");
		Map<String, Object> parts = new LinkedHashMap<>();
		putIfPresent(parts, SCOPE, scope);
		putIfPresent(parts, ACTION, action);
		putIfPresent(parts, IDENTITY, subject.identity());
		putIfPresent(parts, FINGERPRINT, subject.credentialFingerprint());
		putIfPresent(parts, POLICY, policy == null ? null : CanonicalJson.policyDigest(policy));
		if (detector.constrainsResource(policy)) {
			putIfPresent(parts, RESOURCE, resource == null ? null : CanonicalJson.digest(resourceMap(resource)));
		}
		return new DecisionKey(CanonicalJson.digest(parts));
	}

	/** The plain digest, which is also the form Redis stores the key under. */
	@Override
	public String toString() {
		return value;
	}

	// Built by hand, so a new Resource field only enters the key deliberately (guarded by DecisionKeyTest).
	static Map<String, Object> resourceMap(ValidationRequest.Resource resource) {
		Map<String, Object> map = new LinkedHashMap<>();
		putIfPresent(map, RESOURCE_TYPE, resource.type());
		putIfPresent(map, RESOURCE_ID, resource.id());
		putIfPresent(map, RESOURCE_ENTITY, resource.entity() == null ? null : CanonicalJson.digest(resource.entity()));
		return map;
	}

	private static void putIfPresent(Map<String, Object> map, String name, Object value) {
		if (value != null) {
			map.put(name, value);
		}
	}
}
