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
import com.kubling.core.CorePlugin;
import com.kubling.core.KublingException;
import com.kubling.core.KublingRuntimeException;
import com.kubling.core.util.ExternalizeUtil;
import com.kubling.core.util.ObjectInputStreamWithClassloader;

import java.io.*;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;


public class ExceptionHolder implements Externalizable {

    // Preserve the UID used by existing clients before static policy initialization was added.
    @Serial
    private static final long serialVersionUID = 4806584403379350586L;
    private static final byte SQL_DIAGNOSTICS_VERSION = 1;

    // These exceptions are reconstructed from diagnostic fields only. This does not
    // grant permission to deserialize their object graphs in the serialized block.
    private static final Set<String> fallbackClasses = Set.of(
            "java.io.IOException", "java.io.EOFException", "java.io.InvalidClassException",
            "java.io.InvalidObjectException", "java.io.NotSerializableException",
            "java.net.ConnectException", "java.net.MalformedURLException", "java.net.NoRouteToHostException",
            "java.net.SocketException", "java.net.SocketTimeoutException", "java.net.UnknownHostException",
            "java.sql.SQLException", "java.sql.SQLWarning", "java.security.GeneralSecurityException",
            "javax.security.auth.login.LoginException", "javax.transaction.xa.XAException",
            "com.kubling.core.crypto.CryptoException", "com.kubling.core.types.TransformationException",
            "com.kubling.net.CommunicationException", "com.kubling.net.ConnectionException",
            "com.kubling.net.socket.SingleInstanceCommunicationException",
            "com.kubling.client.ProcedureErrorInstructionException", "com.kubling.jdbc.KublingSQLException",
            "com.kubling.jdbc.KublingSQLWarning", "com.kubling.jdbc.PartialResultsWarning");

    private Throwable exception;
    private boolean nested = false;

    public ExceptionHolder() {
    }

    public ExceptionHolder(Throwable exception) {
        this.exception = exception;
    }

    public ExceptionHolder(Throwable exception, boolean nested) {
        this.exception = exception;
        this.nested = nested;
    }

    @Override
    public void readExternal(ObjectInput in) throws IOException, ClassNotFoundException {
        List<String> classNames = ExternalizeUtil.readList(in, String.class);
        String message = (String) in.readObject();
        StackTraceElement[] stackTrace = (StackTraceElement[]) in.readObject();
        String code = (String) in.readObject();
        ExceptionHolder causeHolder = (ExceptionHolder) in.readObject();
        byte[] serializedException = (byte[]) in.readObject();

        this.exception = readFromByteArray(serializedException);

        if (this.exception == null) {
            Throwable t = buildException(classNames, message, stackTrace, code);
            if (causeHolder != null) {
                t.initCause(causeHolder.exception);
            }
            this.exception = t;

            if (this.exception instanceof SQLException) {
                try {
                    int count = in.readInt();
                    for (int i = 0; i < count; i++) {
                        ExceptionHolder next = (ExceptionHolder) in.readObject();
                        if (next.exception instanceof SQLException) {
                            ((SQLException) this.exception).setNextException((SQLException) next.exception);
                        }
                    }
                } catch (EOFException | OptionalDataException e) {
                    // Nothing to do here
                }
                this.exception = readSqlDiagnostics(in, (SQLException) this.exception);
            } else if (!classNames.isEmpty() && SourceWarning.class.getName().equals(classNames.getFirst())) {
                try {
                    String connectorBindingName = in.readUTF();
                    String modelName = in.readUTF();
                    boolean partial = in.readBoolean();
                    this.exception = new SourceWarning(modelName, connectorBindingName, this.exception.getCause(), partial);
                } catch (EOFException | OptionalDataException e) {
                    // for backwards compatibility
                }
            }
        }
    }

    @Override
    public void writeExternal(ObjectOutput out) throws IOException {
        List<String> classNames = new ArrayList<>();
        Class<?> clazz = exception.getClass();
        while (clazz != null) {
            if (clazz == Throwable.class || clazz == Exception.class) {
                break;
            }
            classNames.add(clazz.getName());
            clazz = clazz.getSuperclass();
        }
        ExternalizeUtil.writeList(out, classNames);
        out.writeObject(exception.getMessage());
        out.writeObject(exception.getStackTrace());
        if (exception instanceof KublingException) {
            out.writeObject(((KublingException) exception).getCode());
        } else {
            out.writeObject(null);
        }

        // specify that this cause is nested exception; not top level
        if (this.exception.getCause() != null && this.exception.getCause() != this.exception) {
            out.writeObject(new ExceptionHolder(this.exception.getCause(), true));
        } else {
            out.writeObject(null);
        }

        // only for the top level exception write the serialized block for the object
        if (!nested) {
            out.writeObject(writeAsByteArray(this.exception));
        } else {
            out.writeObject(null);
        }
        // handle SQLException chains
        if (exception instanceof SQLException) {
            if (nested) {
                out.writeInt(0);
            } else {
                SQLException se = (SQLException) exception;
                SQLException next = se.getNextException();
                int count = 0;
                while (next != null) {
                    count++;
                    next = next.getNextException();
                }
                out.writeInt(count);
                next = se.getNextException();
                while (next != null) {
                    out.writeObject(new ExceptionHolder(next, true));
                    next = next.getNextException();
                }
            }
            // Optional Externalizable tail: old readers skip it, and old writers need not supply it.
            // Nested causes have no serialized block, so diagnostics must survive independently of that block.
            SQLException sql = (SQLException) exception;
            out.writeByte(SQL_DIAGNOSTICS_VERSION);
            out.writeObject(sql.getSQLState());
            out.writeInt(sql.getErrorCode());
        } else if (exception instanceof SourceWarning sw) {
            out.writeUTF(sw.getConnectorBindingName());
            out.writeUTF(sw.getModelName());
            out.writeBoolean(sw.isPartialResultsError());
        }
    }

    public Throwable getException() {
        return exception;
    }

    private SQLException readSqlDiagnostics(ObjectInput in, SQLException fallback)
            throws IOException, ClassNotFoundException {
        byte version;
        try {
            version = in.readByte();
        } catch (EOFException e) {
            return fallback;
        } catch (OptionalDataException e) {
            if (e.eof) {
                return fallback;
            }
            throw e;
        }
        if (version != SQL_DIAGNOSTICS_VERSION) {
            throw new StreamCorruptedException("Unsupported SQL diagnostic version: " + version);
        }
        Object state = in.readObject();
        if (state != null && !(state instanceof String)) {
            throw new StreamCorruptedException("Expected a SQLState String");
        }
        int vendorCode = in.readInt();
        SQLException result = ExceptionUtil.copySQLException(fallback, fallback.getMessage(), (String) state,
                vendorCode, fallback.getCause());
        result.setStackTrace(fallback.getStackTrace());
        if (fallback.getNextException() != null) {
            result.setNextException(fallback.getNextException());
        }
        return result;
    }

    private Throwable buildException(
            List<String> classNames, String message, StackTraceElement[] stackTrace, String code) {
        String originalClass = Exception.class.getName();

        if (!classNames.isEmpty()) {
            originalClass = classNames.getFirst();
        }

        String diagnostic = CorePlugin.Util.getString("ExceptionHolder.converted_exception", message, originalClass);

        Throwable result = null;
        for (String className : classNames) {
            if (className == null) {
                continue;
            }
            try {
                if (!fallbackClasses.contains(className)) {
                    ObjectInputStreamWithClassloader.checkClass(className);
                }
                Class<? extends Throwable> type = Class.forName(className, false, ExceptionHolder.class.getClassLoader())
                        .asSubclass(Throwable.class);
                result = type.getConstructor(String.class).newInstance(diagnostic);
                break;
            } catch (ReflectiveOperationException | ClassCastException | SecurityException | LinkageError e) {
                // Try an explicitly permitted superclass without initializing a rejected class.
            }
        }

        if (result == null) {
            result = new KublingRuntimeException(diagnostic);
        }
        if (result instanceof KublingException checked) {
            checked.setCode(code);
            checked.setOriginalType(originalClass);
        } else if (result instanceof KublingRuntimeException runtime) {
            runtime.setCode(code);
        }

        result.setStackTrace(stackTrace);
        return result;
    }

    private byte[] writeAsByteArray(Throwable t) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            ObjectOutputStream oos = new ObjectOutputStream(baos);
            oos.writeObject(t);
            oos.flush();
            oos.close();
            return baos.toByteArray();
        } catch (IOException e) {
            return null;
        }
    }

    private Throwable readFromByteArray(byte[] contents) {
        // only for top level we would have the contents as not null.
        if (contents != null) {
            ByteArrayInputStream bais = new ByteArrayInputStream(contents);
            try (ObjectInputStream ois = new ObjectInputStreamWithClassloader(
                    bais, ExceptionHolder.class.getClassLoader())) {
                return (Throwable) ois.readObject();
            } catch (Exception e) {
                //
            }
        }
        return null;
    }

    public static List<ExceptionHolder> toExceptionHolders(List<? extends Throwable> throwables) {
        List<ExceptionHolder> list = new ArrayList<>();
        for (Throwable t : throwables) {
            list.add(new ExceptionHolder(t));
        }
        return list;
    }

    public static List<Throwable> toThrowables(List<ExceptionHolder> exceptionHolders) {
        List<Throwable> list = new ArrayList<>();
        for (ExceptionHolder e : exceptionHolders) {
            list.add(e.getException());
        }
        return list;
    }

}
