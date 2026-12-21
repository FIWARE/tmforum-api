package org.fiware.tmforum.common.test;

import org.fiware.tmforum.accesspolicy.GovernedEntityTypes;
import org.fiware.tmforum.accesspolicy.PolicyCarrier;
import org.fiware.tmforum.accesspolicy.PolicyResourceView;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Modifier;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * Finds the carried types of a module that the same module has no {@link PolicyResourceView} for. A view is only
 * found next to its carrier, so a module that holds a carrier but no view would deny every governed read of its type.
 */
public final class PolicyViewCoverage {

	private static final String CLASS_SUFFIX = ".class";

	private PolicyViewCoverage() {
	}

	/**
	 * The carried types in the classes directory {@code anchor} was loaded from without a view there.
	 * Carriers and views are built with {@code null} arguments, so their type accessors must not touch them.
	 */
	public static List<Class<?>> unviewedCarriedTypes(Class<?> anchor) {
		List<Class<?>> classes = moduleClasses(anchor);
		List<Class<?>> viewed = classes.stream()
				.filter(PolicyResourceView.class::isAssignableFrom)
				.<Class<?>>map(type -> ((PolicyResourceView<?>) instantiate(type)).viewedType())
				.toList();
		List<Class<?>> carried = classes.stream()
				.filter(PolicyCarrier.class::isAssignableFrom)
				.<Class<?>>map(type -> ((PolicyCarrier<?>) instantiate(type)).carriedType())
				.toList();
		if (carried.isEmpty()) {
			throw new IllegalStateException("No policy carrier next to " + anchor.getName());
		}
		return carried.stream()
				.filter(type -> viewed.stream().noneMatch(view -> view.isAssignableFrom(type)))
				.toList();
	}

	/**
	 * The entity types the carriers next to {@code anchor} govern that {@link GovernedEntityTypes#ALL} misses; a
	 * module without such a carrier would pass references to them through undecided.
	 */
	public static Set<String> entityTypesMissingFromAll(Class<?> anchor) {
		Set<String> missing = new TreeSet<>();
		moduleClasses(anchor).stream()
				.filter(PolicyCarrier.class::isAssignableFrom)
				.flatMap(type -> ((PolicyCarrier<?>) instantiate(type)).entityTypes().stream())
				.filter(type -> !GovernedEntityTypes.ALL.contains(type))
				.forEach(missing::add);
		return missing;
	}

	private static List<Class<?>> moduleClasses(Class<?> anchor) {
		Path root;
		try {
			root = Path.of(anchor.getProtectionDomain().getCodeSource().getLocation().toURI());
		} catch (URISyntaxException e) {
			throw new IllegalStateException(e);
		}
		if (!Files.isDirectory(root)) {
			throw new IllegalStateException(anchor.getName() + " is not loaded from a classes directory: " + root);
		}
		try (Stream<Path> files = Files.walk(root)) {
			return files.map(root::relativize)
					.map(Path::toString)
					.filter(name -> name.endsWith(CLASS_SUFFIX))
					.map(name -> name.substring(0, name.length() - CLASS_SUFFIX.length())
							.replace(root.getFileSystem().getSeparator(), "."))
					.<Class<?>>map(name -> load(name, anchor.getClassLoader()))
					.filter(type -> !type.isInterface() && !Modifier.isAbstract(type.getModifiers()))
					.toList();
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	private static Class<?> load(String name, ClassLoader loader) {
		try {
			return Class.forName(name, false, loader);
		} catch (ClassNotFoundException e) {
			throw new IllegalStateException(e);
		}
	}

	private static Object instantiate(Class<?> type) {
		Constructor<?> constructor = type.getDeclaredConstructors()[0];
		try {
			constructor.setAccessible(true);
			return constructor.newInstance(new Object[constructor.getParameterCount()]);
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException("Cannot build " + type.getName(), e);
		}
	}
}
