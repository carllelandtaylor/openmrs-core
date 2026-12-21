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

import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.annotation.Pointcut;
import org.openmrs.OpenmrsObject;
import org.openmrs.aop.event.PurgeServiceEvent;
import org.openmrs.aop.event.RetireServiceEvent;
import org.openmrs.aop.event.SaveServiceEvent;
import org.openmrs.aop.event.UnretireServiceEvent;
import org.openmrs.aop.event.UnvoidServiceEvent;
import org.openmrs.aop.event.VoidServiceEvent;
import org.openmrs.event.EntityEvent;
import org.openmrs.event.EventPublisher;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.Optional;
import java.util.function.Function;

/**
 * Publishes {@link SaveServiceEvent}, {@link VoidServiceEvent}, {@link UnvoidServiceEvent},
 * {@link RetireServiceEvent}, and {@link UnretireServiceEvent}.
 * <p>
 * It is registered after transaction advice so that {@link org.openmrs.event.outbox.OutboxEventListener},
 * {@link org.springframework.transaction.event.TransactionalEventListener} and
 * {@link org.springframework.context.event.EventListener}
 * can run in the same transaction.
 * <p>
 * Events are published synchronously before the service method executes. Any exception thrown by a
 * synchronous {@link org.springframework.context.event.EventListener} will propagate out of the
 * advice and abort the service call — this is intentional, as it allows listeners to act as
 * precondition guards. Listeners that must not block the service call should use
 * {@link org.springframework.transaction.event.TransactionalEventListener} (runs after commit) or
 * {@link org.openmrs.event.outbox.OutboxEventListener} (persisted and delivered asynchronously).
 *
 * @since 2.9.0
 */
@Aspect
@Order(50) // Guarantees execution after transaction advice
@Component
public class OpenmrsServiceEventAdvice {

	private final EventPublisher eventPublisher;
	
	public OpenmrsServiceEventAdvice(EventPublisher eventPublisher) {
		this.eventPublisher = eventPublisher;
	}

	/**
	 * Matches OpenmrsService implementations, but not proxies of them such as those created by
	 * TransactionProxyFactoryBean. Wrapping such a proxy in another one would publish events twice, and
	 * would make advice added with {@link org.openmrs.api.context.Context#addAdvice} run before
	 * authorization and validation, and outside the transaction.
	 * <p>
	 * The exclusion must use <code>within</code>. Spring ignores the negation in
	 * <code>!target(..)</code> when deciding which beans to proxy, so it would match the proxies and
	 * not the implementations.
	 */
	@Pointcut("target(org.openmrs.api.OpenmrsService) && !within(org.springframework.aop.SpringProxy+)")
	private void openmrsService() {
	}
	
    /**
     * This intercepts method executions starting with "save" on OpenmrsService.
     */
    @Around("(execution(* *.save*(..)) || execution(* *.create*(..))) && openmrsService()")
    public Object interceptSaveOrCreate(ProceedingJoinPoint pjp) throws Throwable {
		return intercept(pjp, SaveServiceEvent::new);
    }

	/**
	 * This intercepts method executions starting with "void" on OpenmrsService.
	 */
	@Around("execution(* *.void*(..)) && openmrsService()")
	public Object interceptVoid(ProceedingJoinPoint pjp) throws Throwable {
		return intercept(pjp, VoidServiceEvent::new);
	}

	/**
	 * This intercepts method executions starting with "unvoid" on OpenmrsService.
	 */
	@Around("execution(* *.unvoid*(..)) && openmrsService()")
	public Object interceptUnvoid(ProceedingJoinPoint pjp) throws Throwable {
		return intercept(pjp, UnvoidServiceEvent::new);
	}

	/**
	 * This intercepts method executions starting with "retire" on OpenmrsService.
	 */
	@Around("execution(* *.retire*(..)) && openmrsService()")
	public Object interceptRetire(ProceedingJoinPoint pjp) throws Throwable {
		return intercept(pjp, RetireServiceEvent::new);
	}

	/**
	 * This intercepts method executions starting with "unretire" on OpenmrsService.
	 */
	@Around("execution(* *.unretire*(..)) && openmrsService()")
	public Object interceptUnretire(ProceedingJoinPoint pjp) throws Throwable {
		return intercept(pjp, UnretireServiceEvent::new);
	}

	/**
	 * This intercepts method executions starting with "purge" on OpenmrsService.
	 */
	@Around("execution(* *.purge*(..)) && openmrsService()")
	public Object interceptPurge(ProceedingJoinPoint pjp) throws Throwable {
		return intercept(pjp, PurgeServiceEvent::new);
	}
	
	private Object intercept(ProceedingJoinPoint pjp, Function<OpenmrsObject, EntityEvent<?>> eventProducer) throws Throwable {
		getOpenmrsObjectArgument(pjp)
			.ifPresent(object -> eventPublisher.publishEvent(eventProducer.apply(object)));
		return pjp.proceed();
	}

	private Optional<OpenmrsObject> getOpenmrsObjectArgument(ProceedingJoinPoint pjp) {
		if (pjp.getArgs() != null && pjp.getArgs().length > 0 && pjp.getArgs()[0] instanceof OpenmrsObject) {
			return Optional.of((OpenmrsObject) pjp.getArgs()[0]);
		} else {
			return Optional.empty();
		}
	}
}
