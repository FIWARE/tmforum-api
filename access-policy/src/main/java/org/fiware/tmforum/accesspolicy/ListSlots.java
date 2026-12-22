package org.fiware.tmforum.accesspolicy;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Admission of decided lists: a process-wide cap, and a per-subject one so a single caller, an anonymous one keyed by
 * client address, cannot take every slot. Thread-safe; a slot is held from {@link #acquire} until {@link #release}.
 */
final class ListSlots {

	static final String PROCESS_CAPACITY_PROPERTY = AccessPolicyProperties.PREFIX + ".max-concurrent-lists";
	static final String SUBJECT_CAPACITY_PROPERTY = AccessPolicyProperties.PREFIX + ".max-concurrent-lists-per-subject";

	private final AtomicInteger inFlight = new AtomicInteger();
	private final ConcurrentHashMap<String, Integer> perSubject = new ConcurrentHashMap<>();

	/**
	 * Takes a slot for the subject and returns the key to release it with. Throws {@link ListCapacityExceededException}
	 * naming the full cap, and then holds nothing.
	 */
	String acquire(String subjectKey, int capacity, int subjectCapacity) {
		if (inFlight.incrementAndGet() > capacity) {
			inFlight.decrementAndGet();
			throw new ListCapacityExceededException(PROCESS_CAPACITY_PROPERTY, capacity);
		}
		if (perSubject.merge(subjectKey, 1, Integer::sum) > subjectCapacity) {
			release(subjectKey);
			throw new ListCapacityExceededException(SUBJECT_CAPACITY_PROPERTY, subjectCapacity);
		}
		return subjectKey;
	}

	void release(String subjectKey) {
		// an idle subject leaves no entry behind
		perSubject.computeIfPresent(subjectKey, (key, held) -> held > 1 ? held - 1 : null);
		inFlight.decrementAndGet();
	}
}
