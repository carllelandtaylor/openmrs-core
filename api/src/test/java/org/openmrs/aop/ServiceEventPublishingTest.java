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
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.oneOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.aopalliance.intercept.MethodInterceptor;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.openmrs.Concept;
import org.openmrs.GlobalProperty;
import org.openmrs.Location;
import org.openmrs.OpenmrsObject;
import org.openmrs.User;
import org.openmrs.Visit;
import org.openmrs.aop.event.PurgeServiceEvent;
import org.openmrs.aop.event.RetireServiceEvent;
import org.openmrs.aop.event.SaveServiceEvent;
import org.openmrs.aop.event.UnretireServiceEvent;
import org.openmrs.aop.event.UnvoidServiceEvent;
import org.openmrs.aop.event.VoidServiceEvent;
import org.openmrs.api.APIAuthenticationException;
import org.openmrs.api.EncounterService;
import org.openmrs.api.LocationService;
import org.openmrs.api.OpenmrsService;
import org.openmrs.api.PatientService;
import org.openmrs.api.ServiceNotFoundException;
import org.openmrs.api.UserService;
import org.openmrs.api.ValidationException;
import org.openmrs.api.VisitService;
import org.openmrs.api.context.Context;
import org.openmrs.event.EntityEvent;
import org.openmrs.event.outbox.OutboxEventInterceptor;
import org.openmrs.event.outbox.OutboxEventRegistry;
import org.openmrs.event.outbox.OutboxEventService;
import org.openmrs.test.jupiter.BaseContextSensitiveTest;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.context.PayloadApplicationEvent;
import org.springframework.context.event.ApplicationEventMulticaster;
import org.springframework.context.event.ApplicationListenerMethodAdapter;
import org.springframework.context.event.EventListener;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.util.ClassUtils;
import org.springframework.util.ReflectionUtils;

/**
 * Checks that a call to a service publishes its event exactly once and inside the transaction the
 * service begins, and that a call the service rejects publishes no event.
 */
public class ServiceEventPublishingTest extends BaseContextSensitiveTest {
	
	/** The ways a caller can get a service. */
	private enum Lookup {
		
		CONTEXT {
			
			@Override
			<S> S find(Class<S> service, ApplicationContext applicationContext) {
				return Context.getService(service);
			}
		},
		
		/** Finds the bean that Spring injects into a field of the service's type. */
		INJECTION {
			
			@Override
			<S> S find(Class<S> service, ApplicationContext applicationContext) {
				return applicationContext.getBean(service);
			}
		};
		
		abstract <S> S find(Class<S> service, ApplicationContext applicationContext);
	}
	
	/** A service call and the event it should publish. */
	private static class ServiceCall<S, T extends OpenmrsObject> {
		
		private final String description;
		
		private final Class<?> eventType;
		
		private final Class<S> service;
		
		private final Supplier<T> entity;
		
		private final BiConsumer<S, T> call;
		
		ServiceCall(String description, Class<?> eventType, Class<S> service, Supplier<T> entity, BiConsumer<S, T> call) {
			this.description = description;
			this.eventType = eventType;
			this.service = service;
			this.entity = entity;
			this.call = call;
		}
		
		@Override
		public String toString() {
			return description;
		}
	}
	
	/** Thrown by a listener to end the service call before it changes any data. */
	private static class StoppedByListenerException extends RuntimeException {
		
		private static final long serialVersionUID = 1L;
	}
	
	/**
	 * A listener for one type of event about one type of entity. It is not a bean, so each test
	 * registers it.
	 */
	public static class VisitSaveListener {
		
		private final List<Visit> saved = new ArrayList<>();
		
		private Consumer<Visit> onSave = visit -> {};
		
		@EventListener
		public void onSave(SaveServiceEvent<Visit> event) {
			saved.add(event.getEntity());
			onSave.accept(event.getEntity());
		}
	}
	
	@Autowired
	private ApplicationEventMulticaster eventMulticaster;
	
	@Autowired
	private SessionFactory sessionFactory;
	
	@Autowired
	private OutboxEventService outboxEventService;
	
	private final VisitSaveListener visitSaveListener = new VisitSaveListener();
	
	/** Handles the listener's annotated method as Spring does for a listener that is a bean. */
	private final ApplicationListener<ApplicationEvent> visitSaveListenerAdapter = new ApplicationListenerMethodAdapter(
	        "visitSaveListener", VisitSaveListener.class,
	        ClassUtils.getMethod(VisitSaveListener.class, "onSave", SaveServiceEvent.class)) {
		
		@Override
		protected Object getTargetBean() {
			return visitSaveListener;
		}
	};
	
	private final List<EntityEvent<?>> events = new ArrayList<>();
	
	private boolean sessionOpened;
	
	private Consumer<EntityEvent<?>> onEvent = events::add;
	
	/** Registered for each test only, so that it receives no events from other tests. */
	private final ApplicationListener<ApplicationEvent> listener = event -> {
		if (event instanceof PayloadApplicationEvent) {
			Object payload = ((PayloadApplicationEvent<?>) event).getPayload();
			if (payload instanceof EntityEvent) {
				onEvent.accept((EntityEvent<?>) payload);
			}
		}
	};
	
	@BeforeEach
	public void addListeners() {
		eventMulticaster.addApplicationListener(listener);
		eventMulticaster.addApplicationListener(visitSaveListenerAdapter);
	}
	
	@AfterEach
	public void removeListeners() {
		eventMulticaster.removeApplicationListener(listener);
		eventMulticaster.removeApplicationListener(visitSaveListenerAdapter);
	}
	
	/**
	 * Opens a Hibernate session for a test that has no transaction of its own. The base class does not
	 * always do so, because the session it opened may have been closed with an earlier test's
	 * transaction.
	 */
	private void openSession() {
		Context.openSessionWithCurrentUser();
		sessionOpened = true;
	}
	
	@AfterEach
	public void closeOpenedSession() {
		if (sessionOpened) {
			Context.closeSessionWithCurrentUser();
		}
	}
	
	/** Deletes the data a test has committed and loads the standard data again for the next test. */
	private void restoreData() throws SQLException {
		deleteAllData();
		baseSetupWithStandardDataAndAuthentication();
	}
	
	private static Stream<Arguments> serviceCallsAndLookups() {
		return serviceCalls().flatMap(call -> Stream.of(Lookup.values()).map(lookup -> Arguments.of(call, lookup)));
	}
	
	private static Stream<ServiceCall<?, ?>> serviceCalls() {
		return Stream.of(
		    new ServiceCall<>("saveVisit", SaveServiceEvent.class, VisitService.class,
		            () -> Context.getVisitService().getVisit(1), VisitService::saveVisit),
		    new ServiceCall<>("voidVisit", VoidServiceEvent.class, VisitService.class,
		            () -> Context.getVisitService().getVisit(1), (service, visit) -> service.voidVisit(visit, "test")),
		    new ServiceCall<>("unvoidVisit", UnvoidServiceEvent.class, VisitService.class,
		            () -> Context.getVisitService().getVisit(1), VisitService::unvoidVisit),
		    new ServiceCall<>("purgeVisit", PurgeServiceEvent.class, VisitService.class,
		            () -> Context.getVisitService().getVisit(1), VisitService::purgeVisit),
		    new ServiceCall<>("saveLocation", SaveServiceEvent.class, LocationService.class,
		            () -> Context.getLocationService().getLocation(1), LocationService::saveLocation),
		    new ServiceCall<>("retireLocation", RetireServiceEvent.class, LocationService.class,
		            () -> Context.getLocationService().getLocation(1),
		            (service, location) -> service.retireLocation(location, "test")),
		    new ServiceCall<>("unretireLocation", UnretireServiceEvent.class, LocationService.class,
		            () -> Context.getLocationService().getLocation(1), LocationService::unretireLocation),
		    new ServiceCall<>("savePatient", SaveServiceEvent.class, PatientService.class,
		            () -> Context.getPatientService().getPatient(2), PatientService::savePatient),
		    new ServiceCall<>("voidPatient", VoidServiceEvent.class, PatientService.class,
		            () -> Context.getPatientService().getPatient(2),
		            (service, patient) -> service.voidPatient(patient, "test")),
		    new ServiceCall<>("saveUser", SaveServiceEvent.class, UserService.class,
		            () -> Context.getUserService().getUser(501), UserService::saveUser),
		    new ServiceCall<>("createUser", SaveServiceEvent.class, UserService.class, ServiceEventPublishingTest::newUser,
		            (service, user) -> service.createUser(user, "Password123")),
		    new ServiceCall<>("retireEncounterType", RetireServiceEvent.class, EncounterService.class,
		            () -> Context.getEncounterService().getEncounterType(1),
		            (service, type) -> service.retireEncounterType(type, "test")));
	}
	
	private static User newUser() {
		User user = new User(Context.getPersonService().getPerson(2));
		user.setUsername("serviceeventtest");
		return user;
	}
	
	private static Visit newVisit() {
		Visit existing = Context.getVisitService().getVisit(1);
		return new Visit(existing.getPatient(), existing.getVisitType(), new Date());
	}
	
	/** Returns the names of the events that service calls published about any object. */
	private List<String> serviceEvents() {
		return events.stream().map(event -> event.getClass().getSimpleName()).filter(name -> name.endsWith("ServiceEvent"))
		        .collect(Collectors.toList());
	}
	
	private List<String> serviceEventsAbout(Object entity) {
		return events.stream().filter(event -> event.getEntity() == entity).map(event -> event.getClass().getSimpleName())
		        .filter(name -> name.endsWith("ServiceEvent")).collect(Collectors.toList());
	}
	
	private long countEvents(Class<?> eventType, Object entity) {
		return events.stream().filter(event -> eventType.isInstance(event) && event.getEntity() == entity).count();
	}
	
	/**
	 * Makes the listener stop the service call at the first event, and returns a list to which the
	 * listener adds a description of that event.
	 */
	private List<String> stopAtFirstEvent() {
		List<String> published = new ArrayList<>();
		onEvent = event -> {
			published.add(describe(event.getClass(), TransactionSynchronizationManager.isActualTransactionActive()));
			throw new StoppedByListenerException();
		};
		return published;
	}
	
	private static String describe(Class<?> eventType, boolean transactionActive) {
		return eventType.getSimpleName() + (transactionActive ? " inside" : " outside") + " a transaction";
	}
	
	@ParameterizedTest(name = "{0} through {1}")
	@MethodSource("serviceCallsAndLookups")
	public <S, T extends OpenmrsObject> void shouldPublishTheEventOfAServiceCallOnce(ServiceCall<S, T> call, Lookup lookup) {
		T entity = call.entity.get();
		
		call.call.accept(lookup.find(call.service, applicationContext), entity);
		assertEquals(1, countEvents(call.eventType, entity));
		// some implementations then save the object through the service, which publishes an event of its own
		assertThat(serviceEventsAbout(entity), everyItem(is(oneOf(call.eventType.getSimpleName(), "SaveServiceEvent"))));
	}
	
	@ParameterizedTest(name = "{0} through {1}")
	@MethodSource("serviceCallsAndLookups")
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	public <S, T extends OpenmrsObject> void shouldPublishTheEventInTheTransactionTheServiceBegins(ServiceCall<S, T> call,
	        Lookup lookup) {
		openSession();
		T entity = call.entity.get();
		List<String> published = stopAtFirstEvent();
		
		assertThrows(StoppedByListenerException.class,
		    () -> call.call.accept(lookup.find(call.service, applicationContext), entity));
		assertEquals(Collections.singletonList(describe(call.eventType, true)), published);
	}
	
	/**
	 * Finds the services instead of listing them. It calls purge methods because they accept an empty
	 * object: the service neither validates the object nor sets data on it before publishing the event.
	 */
	@ParameterizedTest
	@EnumSource(Lookup.class)
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	public void shouldPublishThePurgeEventOfEveryServiceInTheTransactionTheServiceBegins(Lookup lookup) {
		openSession();
		Set<String> checked = new TreeSet<>();
		Set<String> incorrect = new TreeSet<>();
		for (Class<?> service : registeredServices()) {
			Optional<Method> method = purgeMethod(service);
			if (!method.isPresent()) {
				continue;
			}
			List<String> published = stopAtFirstEvent();
			Object[] args = new Object[method.get().getParameterCount()];
			args[0] = BeanUtils.instantiateClass(method.get().getParameterTypes()[0]);
			
			try {
				ReflectionUtils.invokeMethod(method.get(), lookup.find(service, applicationContext), args);
			}
			catch (StoppedByListenerException e) {
				// expected; a missing event is reported below
			}
			checked.add(service.getSimpleName());
			if (!published.equals(Collections.singletonList(describe(PurgeServiceEvent.class, true)))) {
				incorrect.add(service.getSimpleName() + " " + published);
			}
		}
		
		assertThat("services checked: " + checked, checked.size(), greaterThan(10));
		assertThat("services that did not publish a PurgeServiceEvent inside a transaction", incorrect, is(empty()));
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
	
	/** Returns a method that purges a single object of a type that can be instantiated. */
	private static Optional<Method> purgeMethod(Class<?> service) {
		return Stream.of(service.getMethods())
		        .filter(method -> method.getName().startsWith("purge") && method.getParameterCount() == 1
		                && OpenmrsObject.class.isAssignableFrom(method.getParameterTypes()[0])
		                && ClassUtils.hasConstructor(method.getParameterTypes()[0])
		                && !Modifier.isAbstract(method.getParameterTypes()[0].getModifiers()))
		        .min(Comparator.comparing(Method::toString));
	}
	
	@ParameterizedTest
	@EnumSource(Lookup.class)
	public void shouldNotPublishAnEventForACallTheUserIsNotAuthorizedToMake(Lookup lookup) {
		Visit visit = Context.getVisitService().getVisit(1);
		Context.logout();
		
		assertThrows(APIAuthenticationException.class,
		    () -> lookup.find(VisitService.class, applicationContext).saveVisit(visit));
		assertEquals(0, countEvents(SaveServiceEvent.class, visit));
	}
	
	@ParameterizedTest
	@EnumSource(Lookup.class)
	public void shouldNotPublishAnEventForAnObjectThatFailsValidation(Lookup lookup) {
		Visit visit = Context.getVisitService().getVisit(1);
		visit.setStopDatetime(new Date(visit.getStartDatetime().getTime() - 1000));
		
		assertThrows(ValidationException.class, () -> lookup.find(VisitService.class, applicationContext).saveVisit(visit));
		assertEquals(0, countEvents(SaveServiceEvent.class, visit));
	}
	
	@Test
	public void shouldNotPublishAnEventWhenTheFirstArgumentIsNotAnOpenmrsObject() {
		Context.getUserService().saveUserProperty("key", "value");
		assertThat(serviceEvents(), is(empty()));
	}
	
	/**
	 * The service saves each object in the list with a call of its own, and only those calls publish
	 * events.
	 */
	@Test
	public void shouldPublishOneEventForEachObjectInAList() {
		Context.getAdministrationService().saveGlobalProperties(
		    Arrays.asList(new GlobalProperty("first.property", "1"), new GlobalProperty("second.property", "2")));
		assertEquals(Arrays.asList("SaveServiceEvent", "SaveServiceEvent"), serviceEvents());
	}
	
	@Test
	public void shouldNotPublishAnEventForACallThatOnlyReads() {
		Context.getVisitService().getVisitsByPatient(Context.getPatientService().getPatient(2));
		
		assertThat(serviceEvents(), is(empty()));
	}
	
	@ParameterizedTest
	@EnumSource(Lookup.class)
	public void shouldPublishTheEventBeforeTheImplementationRuns(Lookup lookup) {
		Visit visit = newVisit();
		List<Integer> idsInListener = new ArrayList<>();
		visitSaveListener.onSave = saved -> idsInListener.add(saved.getVisitId());
		
		lookup.find(VisitService.class, applicationContext).saveVisit(visit);
		assertNotNull(visit.getVisitId());
		assertEquals(Collections.singletonList(null), idsInListener);
	}
	
	@Test
	public void shouldOnlySendATypedListenerEventsAboutItsEntityType() {
		Visit visit = Context.getVisitService().getVisit(1);
		Location location = Context.getLocationService().getLocation(1);
		
		Context.getLocationService().saveLocation(location);
		assertEquals(1, countEvents(SaveServiceEvent.class, location));
		assertThat(visitSaveListener.saved, is(empty()));
		
		Context.getVisitService().saveVisit(visit);
		assertEquals(Collections.singletonList(visit), visitSaveListener.saved);
	}
	
	@ParameterizedTest
	@EnumSource(Lookup.class)
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	public void shouldSaveAChangeAListenerMakesToTheEntity(Lookup lookup) throws SQLException {
		openSession();
		try {
			visitSaveListener.onSave = visit -> visit.setIndication(new Concept(3));
			
			lookup.find(VisitService.class, applicationContext).saveVisit(Context.getVisitService().getVisit(1));
			sessionFactory.getCurrentSession().clear();
			assertEquals(3, Context.getVisitService().getVisit(1).getIndication().getConceptId());
		}
		finally {
			restoreData();
		}
	}
	
	@ParameterizedTest
	@EnumSource(Lookup.class)
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	public void shouldAbortTheCallAndRollBackWhenAListenerThrows(Lookup lookup) throws SQLException {
		openSession();
		try {
			Visit existing = Context.getVisitService().getVisit(1);
			assertNull(existing.getStopDatetime());
			Visit visit = newVisit();
			visitSaveListener.onSave = saved -> {
				existing.setStopDatetime(new Date());
				sessionFactory.getCurrentSession().flush();
				throw new StoppedByListenerException();
			};
			
			assertThrows(StoppedByListenerException.class,
			    () -> lookup.find(VisitService.class, applicationContext).saveVisit(visit));
			assertNull(visit.getVisitId());
			sessionFactory.getCurrentSession().clear();
			assertNull(Context.getVisitService().getVisit(1).getStopDatetime());
		}
		finally {
			restoreData();
		}
	}
	
	/**
	 * Calls the interceptor directly, because it only writes a row for an event type that has an outbox
	 * listener, and no listener exists for this one.
	 */
	@Test
	@Transactional(propagation = Propagation.NOT_SUPPORTED)
	public void shouldRollBackTheOutboxRowForAnEventWithTheServicesTransaction() throws Exception {
		openSession();
		OutboxEventRegistry registry = mock(OutboxEventRegistry.class);
		when(registry.hasOutboxListeners(any())).thenReturn(true);
		ObjectMapper objectMapper = mock(ObjectMapper.class);
		when(objectMapper.writeValueAsString(any())).thenReturn("{}");
		OutboxEventInterceptor interceptor = new OutboxEventInterceptor(outboxEventService, objectMapper, registry);
		long rowsBefore = countOutboxRows();
		List<Long> rowsInListener = new ArrayList<>();
		visitSaveListener.onSave = visit -> {
			interceptor.interceptAndSaveToOutbox(new SaveServiceEvent<>(visit));
			sessionFactory.getCurrentSession().flush();
			rowsInListener.add(countOutboxRows());
			throw new StoppedByListenerException();
		};
		Visit visit = Context.getVisitService().getVisit(1);
		
		assertThrows(StoppedByListenerException.class, () -> Context.getVisitService().saveVisit(visit));
		assertEquals(Collections.singletonList(rowsBefore + 1), rowsInListener);
		assertEquals(rowsBefore, countOutboxRows());
	}
	
	private long countOutboxRows() {
		return sessionFactory.getCurrentSession().createQuery("select count(*) from OutboxEvent", Long.class).uniqueResult();
	}
	
	@Test
	public void shouldPublishTheEventOnceBetweenTheTwoPartsOfAModulesAdvice() {
		List<String> order = new ArrayList<>();
		MethodInterceptor advice = invocation -> {
			if (!"saveVisit".equals(invocation.getMethod().getName())) {
				return invocation.proceed();
			}
			order.add("advice before proceed");
			Object result = invocation.proceed();
			order.add("advice after proceed");
			return result;
		};
		visitSaveListener.onSave = visit -> order.add("event");
		Visit visit = Context.getVisitService().getVisit(1);
		Context.addAdvice(VisitService.class, advice);
		try {
			Context.getVisitService().saveVisit(visit);
		}
		finally {
			Context.removeAdvice(VisitService.class, advice);
		}
		
		assertEquals(Arrays.asList("advice before proceed", "event", "advice after proceed"), order);
	}
}
