package org.fiware.tmforum.accesspolicy.architecture;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaConstructor;
import com.tngtech.archunit.core.domain.JavaParameter;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import org.fiware.tmforum.accesspolicy.ContractPolicyCheck;
import org.fiware.tmforum.accesspolicy.PolicyEnforcingEntityRepository;
import org.fiware.tmforum.accesspolicy.PolicyResolver;
import org.fiware.tmforum.storage.EntityRepository;
import org.fiware.tmforum.storage.StorageAdapter;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.constructors;

/**
 * Pins that the decorator, the composition walk and the contract check read the undecorated adapter: read through the
 * decorator, a composed entity the caller may not see would hide its own restriction.
 */
class StorageAdapterInjectionTest {

	private static final ArchCondition<JavaConstructor> INJECT_THE_STORAGE_ADAPTER =
			new ArchCondition<>("inject the EntityRepository only as @StorageAdapter") {
				@Override
				public void check(JavaConstructor constructor, ConditionEvents events) {
					List<JavaParameter> repositories = constructor.getParameters().stream()
							.filter(parameter -> parameter.getRawType().isEquivalentTo(EntityRepository.class))
							.toList();
					events.add(new SimpleConditionEvent(constructor, !repositories.isEmpty(),
							constructor.getFullName() + " injects no EntityRepository"));
					repositories.forEach(parameter -> events.add(new SimpleConditionEvent(constructor,
							parameter.isAnnotatedWith(StorageAdapter.class),
							constructor.getFullName() + " parameter " + parameter.getIndex()
									+ " lacks @StorageAdapter")));
				}
			};

	@ParameterizedTest
	@ValueSource(classes = {PolicyResolver.class, PolicyEnforcingEntityRepository.class, ContractPolicyCheck.class})
	void everyEntityRepositoryParameterIsTheStorageAdapter(Class<?> type) {
		JavaClasses classes = new ClassFileImporter().importClasses(type);
		constructors().that().areDeclaredIn(type).should(INJECT_THE_STORAGE_ADAPTER).check(classes);
	}
}
