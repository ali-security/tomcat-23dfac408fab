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
package org.apache.tomcat.websocket;

import java.io.IOException;
import java.io.OutputStream;
import java.io.Writer;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import javax.websocket.Extension;
import javax.websocket.SendHandler;
import javax.websocket.SendResult;

import org.easymock.EasyMock;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests that the write timeout is calculated once per message and applied to
 * every write of that message.
 */
public class TestWsRemoteEndpointImplBase {

    private static final long SEND_TIMEOUT = 60 * 1000;


    @Test
    public void testAsyncTextMessageUsesSingleTimeoutExpiry() throws Exception {
        TesterEndpoint endpoint = new TesterEndpoint();
        endpoint.setSendTimeout(SEND_TIMEOUT);

        // Large enough to be written in several parts
        char[] chars = new char[3 * Constants.DEFAULT_BUFFER_SIZE + 10];
        Arrays.fill(chars, 'a');

        CountDownLatch latch = new CountDownLatch(1);
        List<SendResult> results = new ArrayList<>();
        long start = System.currentTimeMillis();
        endpoint.sendStringByCompletion(new String(chars), new SendHandler() {
            @Override
            public void onResult(SendResult result) {
                results.add(result);
                latch.countDown();
            }
        });
        long end = System.currentTimeMillis();

        Assert.assertTrue(latch.await(5, TimeUnit.SECONDS));
        Assert.assertTrue(results.get(0).isOK());

        Assert.assertTrue(endpoint.getWriteCount() > 1);
        long expiry = endpoint.getExpiry(0);
        Assert.assertTrue(expiry >= start + SEND_TIMEOUT);
        Assert.assertTrue(expiry <= end + SEND_TIMEOUT);
        for (int i = 0; i < endpoint.getWriteCount(); i++) {
            Assert.assertFalse(endpoint.isBlocking(i));
            Assert.assertEquals(expiry, endpoint.getExpiry(i));
        }
    }


    @Test
    public void testAsyncTextMessageNoSendTimeout() throws Exception {
        TesterEndpoint endpoint = new TesterEndpoint();

        endpoint.sendStringByCompletion("test", new SendHandler() {
            @Override
            public void onResult(SendResult result) {
                // NO-OP
            }
        });

        Assert.assertEquals(1, endpoint.getWriteCount());
        Assert.assertFalse(endpoint.isBlocking(0));
        Assert.assertEquals(Long.MAX_VALUE, endpoint.getExpiry(0));
    }


    @Test
    public void testBlockingStreamUsesSingleTimeoutExpiry() throws Exception {
        TesterEndpoint endpoint = new TesterEndpoint();

        long start = System.currentTimeMillis();
        try (OutputStream os = endpoint.getSendStream()) {
            os.write(new byte[100]);
            os.flush();
            Thread.sleep(50);
            os.write(new byte[100]);
            os.flush();
            Thread.sleep(50);
            os.write(new byte[100]);
        }
        long end = System.currentTimeMillis();

        assertSingleBlockingTimeoutExpiry(endpoint, start, end);
    }


    @Test
    public void testBlockingWriterUsesSingleTimeoutExpiry() throws Exception {
        TesterEndpoint endpoint = new TesterEndpoint();

        long start = System.currentTimeMillis();
        try (Writer w = endpoint.getSendWriter()) {
            w.write("abc");
            w.flush();
            Thread.sleep(50);
            w.write("def");
            w.flush();
            Thread.sleep(50);
            w.write("ghi");
        }
        long end = System.currentTimeMillis();

        assertSingleBlockingTimeoutExpiry(endpoint, start, end);
    }


    private static void assertSingleBlockingTimeoutExpiry(TesterEndpoint endpoint, long start, long end) {
        Assert.assertEquals(3, endpoint.getWriteCount());
        long expiry = endpoint.getExpiry(0);
        Assert.assertTrue(expiry >= start + Constants.DEFAULT_BLOCKING_SEND_TIMEOUT);
        Assert.assertTrue(expiry <= end + Constants.DEFAULT_BLOCKING_SEND_TIMEOUT);
        for (int i = 0; i < endpoint.getWriteCount(); i++) {
            Assert.assertTrue(endpoint.isBlocking(i));
            Assert.assertEquals(expiry, endpoint.getExpiry(i));
        }
    }


    private static class TesterEndpoint extends WsRemoteEndpointImplBase {

        private final List<Boolean> blocking = new ArrayList<>();
        private final List<Long> expiries = new ArrayList<>();

        TesterEndpoint() {
            WsSession wsSession = EasyMock.createNiceMock(WsSession.class);
            EasyMock.expect(wsSession.getUserProperties()).andReturn(new HashMap<>()).anyTimes();
            EasyMock.replay(wsSession);
            setSession(wsSession);
            setTransformation(new TesterTransformation());
        }

        @Override
        protected void doWrite(SendHandler handler, long blockingWriteTimeoutExpiry, ByteBuffer... data) {
            throw new IllegalStateException();
        }

        @Override
        protected void doWrite(SendHandler handler, boolean blocking, long writeTimeoutExpiry,
                ByteBuffer... data) {
            synchronized (this) {
                this.blocking.add(Boolean.valueOf(blocking));
                this.expiries.add(Long.valueOf(writeTimeoutExpiry));
            }
            for (ByteBuffer buffer : data) {
                buffer.position(buffer.limit());
            }
            try {
                // Make any recalculation of the timeout expiry visible
                Thread.sleep(20);
            } catch (InterruptedException e) {
                handler.onResult(new SendResult(e));
                return;
            }
            handler.onResult(new SendResult());
        }

        @Override
        protected boolean isMasked() {
            return false;
        }

        @Override
        protected void doClose() {
            // NO-OP
        }

        synchronized int getWriteCount() {
            return expiries.size();
        }

        synchronized long getExpiry(int index) {
            return expiries.get(index).longValue();
        }

        synchronized boolean isBlocking(int index) {
            return blocking.get(index).booleanValue();
        }
    }


    private static class TesterTransformation implements Transformation {

        @Override
        public boolean validateRsvBits(int i) {
            return false;
        }

        @Override
        public boolean validateRsv(int rsv, byte opCode) {
            return false;
        }

        @Override
        public void setNext(Transformation t) {
            // NO-OP
        }

        @Override
        public List<MessagePart> sendMessagePart(List<MessagePart> messageParts) {
            return messageParts;
        }

        @Override
        public TransformationResult getMoreData(byte opCode, boolean fin, int rsv, ByteBuffer dest)
                throws IOException {
            return TransformationResult.UNDERFLOW;
        }

        @Override
        public Extension getExtensionResponse() {
            return null;
        }

        @Override
        public void close() {
            // NO-OP
        }
    }
}
