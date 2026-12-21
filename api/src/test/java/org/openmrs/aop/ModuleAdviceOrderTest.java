/**
 * This Source Code Form is subject to the terms of the Mozilla Public License,
 * v. 2.0. If a copy of the MPL was not distributed with this file, You can
 * obtain one at http://mozilla.org/MPL/2.0/. OpenMRS is also distributed under
 * the terms of the Healthcare Disclaimer located at http://openmrs.org/license.
 *
 * Copyright (C) OpenMRS Inc. OpenMRS is a registered trademark and the OpenMRS
 * graphic logo is a trademark of OpenMRS Inc.
 */
package org.openmrs.aop;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Array;
import java.lang.reflect.Method;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import org.aopalliance.aop.Advice;
import org.aopalliance.intercept.MethodInterceptor;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.openmrs.Patient;
import org.openmrs.User;
import org.openmrs.Visit;
import org.openmrs.api.APIAuthenticationException;
import org.openmrs.api.OpenmrsService;
import org.openmrs.api.ServiceNotFoundException;
import org.openmrs.api.ValidationException;
import org.openmrs.api.VisitService;
import org.openmrs.api.context.Context;
import org.openmrs.api.context.ServiceContext;
import org.openmrs.api.impl.BaseOpenmrsService;
import org.openmrs.api.impl.VisitServiceImpl;
import org.openmrs.test.jupiter.BaseContextSensitiveTest;
import org.springframework.aop.Advisor;
import org.springframework.aop.MethodBeforeAdvice;
import org.springframework.aop.framework.AopProxyUtils;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.aop.support.annotation.AnnotationMatchingPointcut;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.support.BeanDefinitionBuilder;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionAttribute;
import org.springframework.transaction.interceptor.TransactionProxyFactoryBean;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.ClassUtils;
import org.springframework.util.ReflectionUtils;

/**
 * Checks when advice added with {@link Context#addAdvice} or {@link Context#addAdvisor} runs. It
 * should run after the service has checked the user's privileges, set required data, validated the
 * object and begun its transaction, and directly before the service implementation.
 * <p>
 * Tests that need the service to begin its own transaction run without the transaction that
 * {@link BaseContextSensitiveTest} would otherwise begin.
 */
public class ModuleAdviceOrderTest extends BaseContextSensitiveTest {
	
	/** Thrown by an advice to end the call before it reaches the service implementation. */
	private static class StoppedByAdviceException extends RuntimeException {
		
		private static final long serialVersionUID = 1L;
	}
	
	/** A service declared the way modules declare theirs. */
	public interface ExampleModuleService extends OpenmrsService {
		
		Visit saveVisit(Visit visit);
	}
	
	public static class ExampleModuleServiceImpl extends BaseOpenmrsService implements ExampleModuleService {
		
		@Override
		@Transactional
		public Visit saveVisit(Visit visit) {
			return visit;
		}
	}
	
	@Autowired
	private PlatformTransactionManager transactionManager;
	
	@Autowired
	private SessionFactory sessionFactory;
	
	@Autowired
	@Qualifier("visitService")
	private VisitService injectedVisitService;
	
	private final List<Runnable> cleanups = new ArrayList<>();
	
	private boolean adviceCalled;
	
	private boolean transactionActiveInAdvice;
	
	@AfterEach
	public void cleanUp() {
		cleanups.forEach(Runnable::run);
	}
	
	/**
	 * Opens a Hibernate session for a test that has no transaction of its own. The base class does not
	 * always do so, because the session it opened may have been closed with an earlier test's
	 * transaction.
	 */
	private void openSession() {
		Context.openSessionWithCurrentUser();
		cleanups.add(Context::closeSessionWithCurrentUser);
	}
	
	/** Deletes the data a test has committed and loads the standard data again for the next test. */
	private void restoreData() throws SQLException {
		deleteAllData();
		baseSetupWithStandardDataAndAuthentication();
	}
	
	private void addAdvice(Class<?> service, Advice advice) {
		Context.addAdvice(service, advice);
		cleanups.add(() -> Context.removeAdvice(service, advice));
	}
	
	private void addAdvisor(Class<?> service, Advisor advisor) {
		Context.addAdvisor(service, advisor);
		cleanups.add(() -> Context.removeAdvisor(service, advisor));
	}
	
	/** Adds an advice to VisitService that acts on saveVisit only. */
	private void addSaveVisitAdvice(MethodInterceptor saveVisitAdvice) {
		addAdvice(VisitService.class, onlyFor("saveVisit", saveVisitAdvice));
	}
	
	private static MethodInterceptor onlyFor(String methodName, MethodInterceptor advice) {
		return invocation -> methodName.equals(invocation.getMethod().getName()) ? advice.invoke(invocation)
		        : invocation.proceed();
	}
	
	private void addRecordingAdvice() {
		addSaveVisitAdvice(invocation -> {
			adviceCalled = true;
			return invocation.proceed();
		});
	}
	
	/**
	 * Adds an advice that records whether a transaction is active and then stops the call, so nothing
	 * is saved.
	 */
	private void addTransactionCheckingAdvice() {
		addSaveVisitAdvice(invocation -> {
			transactionActiveInAdvice = TransactionSynchronizationManager.isActualTransactionActive();
			throw new StoppedByAdviceException();
		});
	}
	
	/**
	 * Adds an advice that runs saveVisit in a transaction, so that a module's own work is atomic with
	 * the save.
	 */
	private void addTransactionalAdvice() {
		addSaveVisitAdvice(invocation -> new TransactionTemplate(transactionManager).execute(status -> {
			try {
				return invocation.proceed();
			}
			catch (RuntimeException e) {
				throw e;
			}
			catch (Throwable e) {
				throw new IllegalStateException(e);
			}
		}));
	}
	
	/** Returns visit 1 with its stop before its start, which VisitValidator rejects. */
	private Visit invalidVisit() {
		Visit visit = Context.getVisitService().getVisit(1);
		visit.setStopDatetime(new Date(visit.getStartDatetime().getTime() - 1000));
		return visit;
	}
	
	@Test
	public void shouldNotRunAdviceForACallTheUserIsNotAuthorizedToMake() {
		addRecordingAdvice();
		Visit visit = Context.getVisitService().getVisit(1);
		Context.logout();
		
		assertThrows(APIAuthenticationException.class, () -> Context.getVisitService().saveVisit(visit));
		assertFalse(adviceCalled);
	}
	
	@Test
	public void shouldNotRunAdviceForAnObjectThatFailsValidation() {
		addRecordingAdvice();
		Visit visit = invalidVisit();
		
		assertThrows(ValidationException.class, () -> Context.getVisitService().saveVisit(visit));
		assertFalse(adviceCalled);
	}
	
	@Test
	public void shouldSetRequiredDataBeforeAdviceRuns() {
		Visit visit = Context.getVisitService().getVisit(1);
		assertNull(visit.getVoidedBy());
		List<User> voidedByInAdvice = new ArrayList<>();
		addAdvice(VisitService.class, onlyFor("voidVisit", invocation -> {
			voidedByInAdvice.add(visit.getVoidedBy());
			return invocation.proceed();
		}));
		
		Context.getVisitService().voidVisit(visit, "test");
		assertEquals(Collections.singletonList(Context.getAuthenticatedUser()), voidedByInAdvice);
	}
	
	@Test
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	public void shouldRunAdviceInTheTransactionTheServiceBegins() {
		openSession();
		addTransactionCheckingAdvice();
		Visit visit = Context.getVisitService().getVisit(1);
		
		assertThrows(StoppedByAdviceException.class, () -> Context.getVisitService().saveVisit(visit));
		assertTrue(transactionActiveInAdvice);
	}
	
	@Test
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	public void shouldRunAdviceInTheTransactionTheServiceBeginsWhenTheServiceIsInjected() {
		openSession();
		addTransactionCheckingAdvice();
		Visit visit = injectedVisitService.getVisit(1);
		
		assertThrows(StoppedByAdviceException.class, () -> injectedVisitService.saveVisit(visit));
		assertTrue(transactionActiveInAdvice);
	}
	
	/** Finds the services instead of listing them, so that it also covers services added later. */
	@Test
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	public void shouldRunAdviceOnEveryServiceInTheTransactionTheServiceBegins() {
		openSession();
		Set<String> checked = new TreeSet<>();
		Set<String> outsideTransaction = new TreeSet<>();
		for (Class<?> service : registeredServices()) {
			Optional<Method> method = methodThatBeginsATransaction(service);
			if (!method.isPresent()) {
				continue;
			}
			addAdvice(service, onlyFor(method.get().getName(), invocation -> {
				checked.add(service.getSimpleName());
				if (!TransactionSynchronizationManager.isActualTransactionActive()) {
					outsideTransaction.add(service.getSimpleName());
				}
				throw new StoppedByAdviceException();
			}));
			
			Object[] args = Stream.of(method.get().getParameterTypes()).map(ModuleAdviceOrderTest::emptyValue).toArray();
			assertThrows(StoppedByAdviceException.class,
			    () -> ReflectionUtils.invokeMethod(method.get(), Context.getService(service), args), method.toString());
		}
		
		assertThat("services checked: " + checked, checked.size(), greaterThan(20));
		assertThat("services whose advice runs outside their transaction", outsideTransaction, is(empty()));
	}
	
	@Test
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	public void shouldRunAdviceOnAServiceAModuleDeclaresInTheTransactionTheServiceBegins() {
		openSession();
		ServiceContext.getInstance().setService(ExampleModuleService.class, declareExampleModuleService());
		addAdvice(ExampleModuleService.class, (MethodInterceptor) invocation -> {
			transactionActiveInAdvice = TransactionSynchronizationManager.isActualTransactionActive();
			throw new StoppedByAdviceException();
		});
		
		assertThrows(StoppedByAdviceException.class, () -> Context.getService(ExampleModuleService.class).saveVisit(null));
		assertTrue(transactionActiveInAdvice);
	}
	
	/**
	 * Declares the same beans as a module's moduleApplicationContext.xml does, and removes them after
	 * the test.
	 */
	private Object declareExampleModuleService() {
		DefaultListableBeanFactory beanFactory = (DefaultListableBeanFactory) applicationContext
		        .getAutowireCapableBeanFactory();
		beanFactory.registerBeanDefinition("exampleModuleServiceTarget",
		    BeanDefinitionBuilder.genericBeanDefinition(ExampleModuleServiceImpl.class).getBeanDefinition());
		beanFactory.registerBeanDefinition("exampleModuleService",
		    BeanDefinitionBuilder.genericBeanDefinition(TransactionProxyFactoryBean.class)
		            .addPropertyReference("transactionManager", "transactionManager")
		            .addPropertyReference("target", "exampleModuleServiceTarget")
		            .addPropertyReference("preInterceptors", "serviceInterceptors")
		            .addPropertyReference("transactionAttributeSource", "transactionAttributeSource").getBeanDefinition());
		cleanups.add(() -> {
			beanFactory.removeBeanDefinition("exampleModuleService");
			beanFactory.removeBeanDefinition("exampleModuleServiceTarget");
		});
		return beanFactory.getBean("exampleModuleService");
	}
	
	/**
	 * Returns the interface of each service bean that can be looked up with {@link Context#getService}.
	 */
	private Set<Class<?>> registeredServices() {
		Set<Class<?>> services = new TreeSet<>(Comparator.comparing(Class::getName));
		for (OpenmrsService bean : applicationContext.getBeansOfType(OpenmrsService.class).values()) {
			for (Class<?> type : ClassUtils.getAllInterfacesForClass(bean.getClass())) {
				if (OpenmrsService.class.isAssignableFrom(type) && isRegistered(type)) {
					services.add(type);
				}
			}
		}
		return services;
	}
	
	private static boolean isRegistered(Class<?> type) {
		try {
			Context.getService(type);
			return true;
		}
		catch (ServiceNotFoundException e) {
			return false;
		}
	}
	
	private static Optional<Method> methodThatBeginsATransaction(Class<?> service) {
		Class<?> implementation = AopProxyUtils.ultimateTargetClass(Context.getService(service));
		AnnotationTransactionAttributeSource attributes = new AnnotationTransactionAttributeSource();
		return Stream.of(service.getMethods()).filter(method -> {
			TransactionAttribute attribute = attributes.getTransactionAttribute(method, implementation);
			return attribute != null && attribute.getPropagationBehavior() == TransactionAttribute.PROPAGATION_REQUIRED;
		}).min(Comparator.comparing(Method::toString));
	}
	
	/** Returns zero or false for a primitive type and null for any other type. */
	private static Object emptyValue(Class<?> type) {
		return type.isPrimitive() ? Array.get(Array.newInstance(type, 1), 0) : null;
	}
	
	@Test
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	public void shouldRollBackTheSaveWhenAdviceFailsAfterProceed() throws SQLException {
		openSession();
		try {
			addSaveVisitAdvice(invocation -> {
				invocation.proceed();
				throw new StoppedByAdviceException();
			});
			Visit visit = Context.getVisitService().getVisit(1);
			assertNull(visit.getStopDatetime());
			visit.setStopDatetime(new Date());
			
			assertThrows(StoppedByAdviceException.class, () -> Context.getVisitService().saveVisit(visit));
			sessionFactory.getCurrentSession().clear();
			assertNull(Context.getVisitService().getVisit(1).getStopDatetime());
		}
		finally {
			restoreData();
		}
	}
	
	@Test
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	public void shouldLetTheCallersTransactionCommitAfterARejectedSave() throws SQLException {
		openSession();
		try {
			addTransactionalAdvice();
			
			assertDoesNotThrow(() -> new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
				Visit visit = invalidVisit();
				assertThrows(ValidationException.class, () -> Context.getVisitService().saveVisit(visit));
			}));
		}
		finally {
			restoreData();
		}
	}
	
	@Test
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	public void shouldNotClearTheCallersSessionAfterARejectedSave() {
		openSession();
		addTransactionalAdvice();
		Patient patient = Context.getPatientService().getPatient(2);
		Visit visit = invalidVisit();
		
		assertThrows(ValidationException.class, () -> Context.getVisitService().saveVisit(visit));
		assertTrue(sessionFactory.getCurrentSession().contains(patient));
	}
	
	@Test
	public void shouldGiveAdviceTheServiceImplementationAsItsTarget() {
		List<Object> targets = new ArrayList<>();
		addAdvice(VisitService.class, (MethodBeforeAdvice) (method, args, target) -> targets.add(target));
		
		Context.getVisitService().getVisit(1);
		assertThat(targets.get(0), instanceOf(VisitServiceImpl.class));
	}
	
	/**
	 * The annotation is on VisitServiceImpl and not on VisitService, so the pointcut needs the
	 * implementation class.
	 */
	@Test
	public void shouldMatchAnAdvisorToAnnotationsOnTheServiceImplementation() {
		MethodInterceptor advice = invocation -> {
			adviceCalled = true;
			return invocation.proceed();
		};
		addAdvisor(VisitService.class,
		    new DefaultPointcutAdvisor(AnnotationMatchingPointcut.forMethodAnnotation(Transactional.class), advice));
		
		Context.getVisitService().getVisit(1);
		assertTrue(adviceCalled);
	}
}
