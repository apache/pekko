<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# keepAlive

Injects additional (configured) elements if upstream does not emit for a configured amount of time.

@ref[Time aware operators](../index.md#time-aware-operators)

## Signature

@apidoc[Source.keepAlive](Source) { scala="#keepAlive[U&gt;:Out](maxIdle:scala.concurrent.duration.FiniteDuration,injectedElem:()=&gt;U):FlowOps.this.Repr[U]" java="#keepAlive(java.time.Duration,org.apache.pekko.japi.function.Creator)" }
@apidoc[Flow.keepAlive](Flow) { scala="#keepAlive[U&gt;:Out](maxIdle:scala.concurrent.duration.FiniteDuration,injectedElem:()=&gt;U):FlowOps.this.Repr[U]" java="#keepAlive(java.time.Duration,org.apache.pekko.japi.function.Creator)" }


## Description

The idle period starts when the operator starts and restarts when it receives an upstream element or injects a
keep-alive element. Receiving an upstream element restarts the period even if that element must wait for
downstream demand. The period does not set a minimum gap between elements received downstream.

![keepAlive marble diagram](../../../images/operators/keepAlive.svg)

Available upstream elements take precedence. Without downstream demand, the operator does not generate or queue
keep-alive elements.

## Reactive Streams semantics

@@@div { .callout }

**emits** when there is downstream demand and either an upstream element is available or the idle period has elapsed

**backpressures** when downstream backpressures

**completes** when upstream completes

**cancels** when downstream cancels

@@@

