# Implementation Plan: Run module advice after authorization and validation again on 2.9.x

**Status:** Investigation in progress. No solution has been chosen, and the implementation steps are not written yet.
**Requirements and specs:** https://openmrs.atlassian.net/browse/TRUNK-6929
**Base branch:** `2.9.x`
**Created:** 2026-12-21

---

## Requirements Summary

- On 2.9.x, advice that modules add to core services with `Context.addAdvice` runs before authorization and validation, and outside the service's transaction.
- On 2.8.x it ran after both, inside the transaction. The fix must restore that.
- Service events, added in 2.9.0, must keep working exactly as intended (see "Behaviour to preserve").
- The change of order was not intended: https://github.com/openmrs/openmrs-core/pull/6084#issuecomment-7911100887
- It should be fixed before 2.9.0 is released: https://github.com/openmrs/openmrs-core/pull/6084#issuecomment-7873523063
- Rafal Korytkowski asked to review the fix.

## Background

### What the PR that caused this was for

https://github.com/openmrs/openmrs-core/pull/6084 (ticket: https://openmrs.atlassian.net/browse/TRUNK-6429) lets modules react to data changes without wrapping advice around core services. It added:

1. **Service events.** Core publishes `SaveServiceEvent`, `VoidServiceEvent`, `UnvoidServiceEvent`, `RetireServiceEvent`, `UnretireServiceEvent` or `PurgeServiceEvent` when a matching method is called on an `OpenmrsService` and its first argument is an `OpenmrsObject`. `create*` methods also publish `SaveServiceEvent`. **This is the part that caused the bug.**
2. **Database events.** A Hibernate interceptor publishes `SaveDbEvent` and `DeleteDbEvent`. It does not use the aspect.
3. **An outbox.** Events that have an `@OutboxEventListener` are saved to the `outbox_event` table in the same transaction as the change, and delivered later by a background task that retries failures.
4. **Supporting code.** An aggregator that combines one transaction's events, and more `SchedulerService` methods.

Usage is documented at https://openmrs.atlassian.net/wiki/spaces/docs/pages/1079803925/Application+Events

### Why it used an aspect

The events were first going to be published from `RequiredDataAdvice`. That runs before the transaction starts, and the events need to be inside it, so `OpenmrsServiceEventAdvice` was written as an `@Aspect` instead: https://github.com/openmrs/openmrs-core/pull/6084#discussion_r3280835653

Spring ignores `@Aspect` classes unless support is turned on, so the PR added this to `api/src/main/resources/applicationContext-service.xml`:

```xml
<aop:aspectj-autoproxy proxy-target-class="true" />
```

`OpenmrsServiceEventAdvice` is the only `@Aspect` class in core on 2.9.x.

### How that changed the order

Each core service is two Spring beans. For visits:

- `visitServiceTarget` is the implementation.
- `visitService` is a `TransactionProxyFactoryBean` proxy that adds authorization, required data and validation, logging and the transaction.

The aspect's pointcuts match both, so Spring also wraps the `visitService` proxy in another proxy. `ServiceContext.addAdvice` adds module advice to the outermost proxy, which is now that extra one.

Before (2.8.x):

```
Proxy 1: TransactionProxyFactoryBean
    authorization
    required data + validation
    logging
    start transaction
    MODULE ADVICE
  Proxy 2: Spring's automatic proxy
      join the transaction
    VisitServiceImpl.saveVisit
```

After (2.9.x):

```
Proxy 1: event aspect                  <- the extra proxy
    event aspect (does nothing here)
    MODULE ADVICE
  Proxy 2: TransactionProxyFactoryBean
      authorization
      required data + validation
      logging
      start transaction
    Proxy 3: Spring's automatic proxy
        join the transaction
        event aspect (publishes the event)
      VisitServiceImpl.saveVisit
```

The aspect already skips publishing when its target is a proxy (`AopUtils.isAopProxy`), so that events are not published twice. That avoids duplicates but leaves the extra proxy in place. For core services the extra proxy does nothing useful: the event is published from the inner one.

### Effects of the bug

- Module advice runs for calls the user is not authorized to make.
- It runs for objects that then fail validation.
- Work it does after `proceed()` does not commit or roll back with the save.
- If it wraps `proceed()` in a transaction, a rejected save makes the caller's commit fail with `UnexpectedRollbackException`, even if the caller catches the original exception. With no caller transaction, it clears the Hibernate session instead.

### Confirmed so far

- Five tests on `VisitService`, covering the effects above, all fail on `2.9.x` at 81e64b464.
- The same five tests were reported to pass on 2.9.x with the autoproxy line commented out. That is not a fix, because it stops service events.
- https://github.com/openmrs/openmrs-core/pull/6941 is not the cause: reverting its files was reported to change nothing.
- 2.7.0 was reported to run module advice outside the transaction too, so 2.8.x is the version to compare with.
- `master` turns on the same support with `@EnableAspectJAutoProxy` in `AOPConfig.java`. Whether it has this bug has not been tested.

## Behaviour to preserve

1. Each call publishes its event exactly once.
2. The event is published inside the service's transaction, before the implementation runs.
3. A synchronous listener that throws stops the call and rolls the transaction back. This is intentional and documented in `OpenmrsServiceEventAdvice`.
4. A synchronous listener can change the object before it is saved.
5. A call that rolls back leaves nothing in the outbox.
6. Unauthorized calls and calls that fail validation publish no service event.
7. Services defined by modules still publish events.

## Key Decisions

| Decision | Options Considered | Chosen | Rationale |
|----------|-------------------|--------|-----------|
| How to restore the order | A, B, C, D below | **Undecided** | Waiting for the investigations |

### Candidate solutions being investigated

Each is being prototyped separately. None has reported results yet.

- **A. Narrow the aspect's pointcuts** so they don't match `TransactionProxyFactoryBean` proxies, and Spring creates no extra proxy.
  - Question: does adding `&& !target(org.springframework.aop.framework.Advised)` work, or does Spring handle the negation in a way that stops events being published? Other ways to write the exclusion are being compared.
- **B. Replace the `@Aspect` with a plain Spring advisor** and remove the autoproxy line, which returns to the proxy setup 2.8.x had.
  - Questions: advisor ordering, beans created too early, and whether any module relies on core turning on `@Aspect` support.
- **C. Stop Spring wrapping `TransactionProxyFactoryBean` proxies for any aspect**, including aspects that modules define.
  - Questions: how to replace Spring's automatic proxy creator reliably, and whether modules depend on the wrapping.
- **D. Leave the proxies as they are and have `ServiceContext` add module advice to the inner proxy.**
  - Questions: removing advice, replaced services, services without a `TransactionProxyFactoryBean`, and callers that cast a service to `Advised`.

## Investigation results

To be filled in:

- [ ] Tests that show the wrong order and the transaction problems, for every affected core service, and that pass on 2.8.x
- [ ] Tests that protect the behaviour listed above
- [ ] Results for A, B, C and D against all of those tests
- [ ] Any other problems found
- [ ] Whether `master` is affected

---

## Commits

To be written after a solution is chosen.

## Verification Coverage

To be written after a solution is chosen.

## Risks

- A fix could stop service events without any error, which would also stop outbox listeners for them. The event tests must run against every candidate.
- Modules can define services and aspects in ways core's tests do not cover.

## Test Plan

- [ ] New tests for the order and for service events pass
- [ ] Existing event tests pass, including `OutboxEventIT`
- [ ] All project tests pass: `mvn test`
- [ ] Build succeeds: `mvn clean package`
