/*
 * Copyright Red Hat, Inc. and/or its affiliates
 * and other contributors as indicated by the @author tags and
 * the COPYRIGHT.txt file distributed with this work.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

/*
 * This file was modified as part of the Kubling project.
 */

package com.kubling.client.util;

import com.kubling.client.SourceWarning;
import com.kubling.client.xa.XATransactionException;
import com.kubling.core.ExecutionDiagnosticException;
import com.kubling.core.KublingComponentException;
import com.kubling.core.KublingException;
import com.kubling.core.KublingRuntimeException;
import com.kubling.jdbc.KublingSQLException;
import com.kubling.jdbc.KublingSQLWarning;
import com.kubling.jdbc.PartialResultsWarning;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.sql.SQLException;
import java.sql.SQLWarning;


public class ExceptionUtil {

    public static <T extends Throwable> T getExceptionOfType(Throwable ex, Class<T> cls) {
        while (ex != null) {
            if (cls.isAssignableFrom(ex.getClass())) {
                return cls.cast(ex);
            }
            if (ex.getCause() == ex) {
                break;
            }
            ex = ex.getCause();
        }
        return null;
    }

    public static Throwable convertException(Method method, Throwable exception) {
        boolean canThrowXATransactionException = false;
        boolean canThrowComponentException = false;
        Class<?>[] exceptionClasses = method.getExceptionTypes();
        for (Class<?> exceptionClass : exceptionClasses) {
            if (exceptionClass.isAssignableFrom(exception.getClass())) {
                return exception;
            }
            if (!canThrowComponentException) {
                canThrowComponentException = KublingComponentException.class.isAssignableFrom(exceptionClass);
            }
            if (!canThrowXATransactionException) {
                canThrowXATransactionException = XATransactionException.class.isAssignableFrom(exceptionClass);
            }
        }
        if (canThrowComponentException) {
            return new KublingComponentException(exception);
        }
        if (canThrowXATransactionException) {
            return new XATransactionException(exception);
        }
        if (RuntimeException.class.isAssignableFrom(exception.getClass())) {
            return exception;
        }
        return new KublingRuntimeException(exception);
    }

    /**
     * Strip out the message and optionally the stacktrace
     */
    public static Throwable sanitize(Throwable t, boolean preserveStack) {
        if (t instanceof ExecutionDiagnosticException diagnostic) {
            return new ExecutionDiagnosticException(diagnostic.getCode(), diagnostic.getMessage(),
                    diagnostic.getTarget(), diagnostic.isRetryable());
        }
        if (t instanceof SourceWarning warning) {
            Throwable cause = warning.getCause();
            Throwable sanitizedCause = cause instanceof ExecutionDiagnosticException
                    ? sanitize(cause, preserveStack)
                    : sanitizeGeneric(warning, preserveStack);
            SourceWarning result = new SourceWarning(warning.getModelName(), warning.getConnectorBindingName(),
                    sanitizedCause, warning.isPartialResultsError());
            if (preserveStack) {
                result.setStackTrace(warning.getStackTrace());
            }
            return result;
        }
        return sanitizeGeneric(t, preserveStack);
    }

    private static Throwable sanitizeGeneric(Throwable t, boolean preserveStack) {
        String code;
        if (t instanceof KublingException) {
            code = ((KublingException) t).getCode();
        } else if (t instanceof KublingRuntimeException) {
            code = ((KublingRuntimeException) t).getCode();
        } else {
            code = t.getClass().getName();
        }
        Throwable child = null;
        if (t.getCause() != null && t.getCause() != t) {
            child = sanitize(t.getCause(), preserveStack);
        }
        if (t instanceof SQLException sql) {
            SQLException result = copySQLException(sql, code, sql.getSQLState(), sql.getErrorCode(), child);
            if (sql.getNextException() != null) {
                result.setNextException((SQLException) sanitize(sql.getNextException(), preserveStack));
            }
            result.setStackTrace(preserveStack ? t.getStackTrace() : SourceWarning.EMPTY_STACK_TRACE);
            return result;
        }
        Class<?> clazz = t.getClass();
        Throwable result = null;
        while (clazz != null) {
            if (clazz == Throwable.class || clazz == Exception.class) {
                break;
            }
            Constructor<?> ctor;
            try {
                ctor = clazz.getDeclaredConstructor(String.class);
                result = (Throwable) ctor.newInstance(code);
                break;
            } catch (Exception e) {
                // Nothing to do here
            }
            clazz = clazz.getSuperclass();
        }
        if (result == null) {
            result = new KublingException(code);
        }
        if (result instanceof KublingException) {
            ((KublingException) result).setCode(code);
        } else if (result instanceof KublingRuntimeException runtimeException) {
            runtimeException.setCode(code);
        }
        if (child != null) {
            result.initCause(child);
        }
        if (preserveStack) {
            result.setStackTrace(t.getStackTrace());
        } else {
            result.setStackTrace(SourceWarning.EMPTY_STACK_TRACE);
        }
        return result;
    }

    // Copy diagnostic fields into concrete client-owned types. Never instantiate an arbitrary SQL subtype.
    static SQLException copySQLException(SQLException original, String message, String state, int vendorCode,
                                         Throwable cause) {
        if (original instanceof KublingSQLException) {
            return new KublingSQLException(cause, message, state, vendorCode);
        }
        if (original instanceof KublingSQLWarning) {
            return new KublingSQLWarning(message, state, vendorCode, cause);
        }
        SQLException result;
        if (original instanceof PartialResultsWarning) {
            result = new PartialResultsWarning(message, state, vendorCode);
        } else if (original instanceof SQLWarning) {
            result = new SQLWarning(message, state, vendorCode);
        } else {
            result = new SQLException(message, state, vendorCode);
        }
        if (cause != null) {
            result.initCause(cause);
        }
        return result;
    }
}
