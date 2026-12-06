# Breaking changes

## 26.7

### Transaction isolation

`ConnectionImpl.setTransactionIsolation(int)` now declares `SQLException`. When recompiling code that calls the
concrete implementation, handle or declare this exception. Calls through `java.sql.Connection` already require it.
Existing compiled callers remain binary compatible.

The setter rejects `TRANSACTION_NONE`, invalid JDBC levels, unsupported negotiated levels, and changes during a
local transaction or XA association. Select the level before starting the transaction.

### Custom remote exceptions

Remote exception reconstruction now requires an explicitly trusted exception class. Applications that depend on
receiving a concrete custom exception must register it on the receiving side before reading remote exceptions:

```java
ObjectInputStreamWithClassloader.registerSafeClass(MyException.class);
```

Reconstruction requires a public `String` constructor. Unregistered classes fall back to a permitted superclass or
`KublingRuntimeException`; callers must not depend on receiving their original concrete type.
