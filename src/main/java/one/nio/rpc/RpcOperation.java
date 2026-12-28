/*
 * Copyright 2025 VK
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package one.nio.rpc;

import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.util.Objects;

/**
 * Identifies a logical RPC operation by its service name, operation name and signature.
 * All three parts participate in value equality.
 */
public final class RpcOperation {
    private final String serviceName;
    private final String operationName;
    private final String signature;

    /**
     * Creates an operation identity from the transport's registered service and operation.
     *
     * @param serviceName   logical service name
     * @param operationName logical operation name
     * @param signature     signature registered by the transport, which can be empty for an overload
     *                      without arguments
     * @throws NullPointerException if any argument is null
     */
    public RpcOperation(String serviceName, String operationName, String signature) {
        this.serviceName = Objects.requireNonNull(serviceName, "serviceName");
        this.operationName = Objects.requireNonNull(operationName, "operationName");
        this.signature = Objects.requireNonNull(signature, "signature");
    }

    /**
     * Identifies a Java method by declaring type, method name and JVM descriptor.
     *
     * @param method the resolved method
     * @return the Java operation identity
     * @throws NullPointerException if the method is null
     */
    public static RpcOperation forMethod(Method method) {
        String descriptor = MethodType.methodType(method.getReturnType(), method.getParameterTypes())
                                      .toMethodDescriptorString();
        return new RpcOperation(method.getDeclaringClass().getName(), method.getName(), descriptor);
    }

    /**
     * Returns the logical service name.
     *
     * @return the non-null service name
     */
    public String getServiceName() {
        return serviceName;
    }

    /**
     * Returns the logical operation name.
     *
     * @return the non-null operation name
     */
    public String getOperationName() {
        return operationName;
    }

    /**
     * Returns the signature registered by the transport.
     *
     * @return the non-null signature, which can be empty
     */
    public String getSignature() {
        return signature;
    }

    /**
     * Compares this operation with another value by service name, operation name and signature.
     *
     * @param obj value to compare, possibly null
     * @return true if all three fields match
     */
    @Override
    public boolean equals(Object obj) {
        if (this == obj) {
            return true;
        }
        if (!(obj instanceof RpcOperation)) {
            return false;
        }
        RpcOperation other = (RpcOperation) obj;
        return serviceName.equals(other.serviceName)
                && operationName.equals(other.operationName)
                && signature.equals(other.signature);
    }

    /**
     * Computes a hash code from the service name, operation name and signature.
     *
     * @return the operation's hash code
     */
    @Override
    public int hashCode() {
        int hash = serviceName.hashCode();
        hash = 31 * hash + operationName.hashCode();
        return 31 * hash + signature.hashCode();
    }

    /**
     * Formats the service, operation and signature for diagnostics.
     *
     * @return the formatted operation identity
     */
    @Override
    public String toString() {
        return serviceName + '/' + operationName + ' ' + signature;
    }
}
