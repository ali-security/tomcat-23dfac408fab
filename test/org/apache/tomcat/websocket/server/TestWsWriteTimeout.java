/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.apache.tomcat.websocket.server;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import javax.servlet.Filter;
import javax.servlet.FilterRegistration;
import javax.servlet.ServletContext;
import javax.websocket.SendHandler;
import javax.websocket.SendResult;

import org.easymock.EasyMock;
import org.junit.Assert;
import org.junit.Test;

import org.apache.tomcat.util.net.SocketWrapperBase;
import org.apache.tomcat.websocket.Transformation;
import org.apache.tomcat.websocket.WsSession;

/**
 * Tests that server side WebSocket write timeouts are always applied, are based
 * on the complete message and also apply to blocking writes.
 */
public class TestWsWriteTimeout {

    /*
     * Two writes that time out at exactly the same time must both be timed
     * out. Previously, the second write was silently dropped from the set of
     * writes being tracked and was never timed out.
     */
    @Test
    public void testNonBlockingWritesWithSameTimeoutExpiry() throws Exception {
        WsServerContainer serverContainer = createServerContainer();
        SocketWrapperBase<?> socketWrapper = createNeverWritableSocketWrapper();

        TesterEndpoint endpoint1 = new TesterEndpoint(socketWrapper, serverContainer);
        TesterEndpoint endpoint2 = new TesterEndpoint(socketWrapper, serverContainer);
        TesterSendHandler handler1 = new TesterSendHandler();
        TesterSendHandler handler2 = new TesterSendHandler();

        // Both writes have exactly the same, already expired, timeout
        long writeTimeoutExpiry = System.currentTimeMillis() - 1000;

        // The client never reads so neither write can complete
        endpoint1.doWrite(handler1, false, writeTimeoutExpiry, ByteBuffer.wrap(new byte[] { 1 }));
        endpoint2.doWrite(handler2, false, writeTimeoutExpiry, ByteBuffer.wrap(new byte[] { 2 }));

        serverContainer.getTimeout().backgroundProcess();

        assertTimedOut(handler1);
        assertTimedOut(handler2);
    }


    /*
     * The write timeout applies to the complete message. Further progress on a
     * non-blocking write must not extend the timeout.
     */
    @Test
    public void testNonBlockingWriteTimeoutNotExtended() throws Exception {
        WsServerContainer serverContainer = createServerContainer();
        SocketWrapperBase<?> socketWrapper = createNeverWritableSocketWrapper();

        TesterEndpoint endpoint = new TesterEndpoint(socketWrapper, serverContainer);
        // Previously, each further write attempt re-registered the endpoint
        // with a new expiry calculated from this timeout
        endpoint.setSendTimeout(60 * 1000);
        TesterSendHandler handler = new TesterSendHandler();

        long writeTimeoutExpiry = System.currentTimeMillis() - 1000;
        endpoint.doWrite(handler, false, writeTimeoutExpiry, ByteBuffer.wrap(new byte[] { 1 }));

        // The socket signals that more data may be written (e.g. the client
        // read a few bytes) but the write still does not complete.
        endpoint.onWritePossible(true);
        endpoint.onWritePossible(true);

        Assert.assertEquals(writeTimeoutExpiry, endpoint.getTimeoutExpiry());

        serverContainer.getTimeout().backgroundProcess();

        assertTimedOut(handler);
    }


    /*
     * Blocking writes must be terminated when the write timeout for the
     * message expires.
     */
    @Test
    public void testBlockingWriteTimeout() throws Exception {
        WsServerContainer serverContainer = createServerContainer();

        CountDownLatch socketClosed = new CountDownLatch(1);
        SocketWrapperBase<?> socketWrapper = EasyMock.createNiceMock(SocketWrapperBase.class);
        // The blocked flush must not block the close of the socket
        EasyMock.makeThreadSafe(socketWrapper, false);
        EasyMock.expect(Boolean.valueOf(socketWrapper.flush(true))).andAnswer(() -> {
            // The client does not read so the flush blocks until the socket is
            // closed
            if (socketClosed.await(10, TimeUnit.SECONDS)) {
                throw new IOException("Socket closed");
            }
            return Boolean.TRUE;
        }).anyTimes();
        socketWrapper.close();
        EasyMock.expectLastCall().andAnswer(() -> {
            socketClosed.countDown();
            return null;
        }).anyTimes();
        EasyMock.replay(socketWrapper);

        TesterEndpoint endpoint = new TesterEndpoint(socketWrapper, serverContainer);
        TesterSendHandler handler = new TesterSendHandler();

        long writeTimeoutExpiry = System.currentTimeMillis() + 500;
        Thread writer = new Thread(() -> endpoint.doWrite(handler, true, writeTimeoutExpiry, ByteBuffer.allocate(0)));
        writer.start();

        // Wait until the write timeout has expired
        while (System.currentTimeMillis() <= writeTimeoutExpiry) {
            Thread.sleep(100);
        }
        serverContainer.getTimeout().backgroundProcess();

        assertTimedOut(handler);
        Assert.assertEquals(0, socketClosed.getCount());

        writer.join(10000);
        Assert.assertFalse(writer.isAlive());
    }


    private static void assertTimedOut(TesterSendHandler handler) throws InterruptedException {
        Assert.assertTrue("The write was not timed out", handler.await());
        SendResult result = handler.getResult();
        Assert.assertFalse(result.isOK());
        Assert.assertTrue(result.getException() instanceof SocketTimeoutException);
    }


    private static WsServerContainer createServerContainer() {
        ServletContext servletContext = EasyMock.createNiceMock(ServletContext.class);
        FilterRegistration.Dynamic filterRegistration = EasyMock.createNiceMock(FilterRegistration.Dynamic.class);
        EasyMock.expect(servletContext.addFilter(EasyMock.anyString(), EasyMock.anyObject(Filter.class)))
                .andReturn(filterRegistration).anyTimes();
        EasyMock.replay(servletContext, filterRegistration);
        return new WsServerContainer(servletContext);
    }


    /*
     * Simulates a client that has stopped reading. Uses the non-async IO code
     * path. The socket is never ready for write so non-blocking writes never
     * complete.
     */
    private static SocketWrapperBase<?> createNeverWritableSocketWrapper() {
        SocketWrapperBase<?> socketWrapper = EasyMock.createNiceMock(SocketWrapperBase.class);
        EasyMock.replay(socketWrapper);
        return socketWrapper;
    }


    private static class TesterEndpoint extends WsRemoteEndpointImplServer {

        TesterEndpoint(SocketWrapperBase<?> socketWrapper, WsServerContainer serverContainer) {
            super(socketWrapper, null, serverContainer);
            WsSession wsSession = EasyMock.createNiceMock(WsSession.class);
            EasyMock.replay(wsSession);
            setSession(wsSession);
            Transformation transformation = EasyMock.createNiceMock(Transformation.class);
            EasyMock.replay(transformation);
            setTransformation(transformation);
        }
    }


    private static class TesterSendHandler implements SendHandler {

        private final CountDownLatch latch = new CountDownLatch(1);
        private volatile SendResult result = null;

        @Override
        public void onResult(SendResult result) {
            this.result = result;
            latch.countDown();
        }

        boolean await() throws InterruptedException {
            return latch.await(5, TimeUnit.SECONDS);
        }

        SendResult getResult() {
            return result;
        }
    }
}
