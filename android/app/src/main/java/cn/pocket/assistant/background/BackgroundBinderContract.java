package cn.pocket.assistant.background;

import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.SharedMemory;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/** Shared bounded wire contract; also compiled into the standalone shell helper. */
public final class BackgroundBinderContract {
    public static final String DESCRIPTOR = "cn.pocket.assistant.background.IRestrictedBackgroundBridge.v2";
    public static final int IDENTITY = IBinder.FIRST_CALL_TRANSACTION;
    public static final int REQUEST = IBinder.FIRST_CALL_TRANSACTION + 1;
    public static final int MAX_REQUEST_BYTES = 16_384;
    public static final int MAX_RESPONSE_BYTES = 12_000_000;
    public static final String ATTACH = "attach_background_helper_v2";
    private BackgroundBinderContract() {}

    public static int[] identity(IBinder binder) throws RemoteException {
        Parcel data = Parcel.obtain(); Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            if (!binder.transact(IDENTITY, data, reply, 0)) throw new RemoteException("Unsupported helper identity transaction.");
            reply.readException();
            return reply.createIntArray();
        } finally { data.recycle(); reply.recycle(); }
    }

    /** Large screenshots use read-only shared memory, never a multi-megabyte Binder transaction. */
    public static String request(IBinder binder, String request) throws Exception {
        if (request == null || request.getBytes(StandardCharsets.UTF_8).length > MAX_REQUEST_BYTES)
            throw new IllegalArgumentException("Request exceeds the restricted bridge limit.");
        Parcel data = Parcel.obtain(); Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR); data.writeString(request);
            if (!binder.transact(REQUEST, data, reply, 0)) throw new RemoteException("Unsupported helper request transaction.");
            reply.readException();
            SharedMemory memory = reply.readTypedObject(SharedMemory.CREATOR);
            if (memory == null) throw new RemoteException("Missing helper response.");
            try {
                int length = memory.getSize();
                if (length < 1 || length > MAX_RESPONSE_BYTES) throw new RemoteException("Helper response exceeds limit.");
                ByteBuffer buffer = memory.mapReadOnly();
                try { byte[] bytes = new byte[length]; buffer.get(bytes); return new String(bytes, StandardCharsets.UTF_8); }
                finally { SharedMemory.unmap(buffer); }
            } finally { memory.close(); }
        } finally { data.recycle(); reply.recycle(); }
    }
}
