package org.afferfree;

import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.os.SystemClock;

import org.afferfree.protocol.Prism;
import org.afferfree.protocol.Titan;
import org.afferfree.protocol.Transport;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

final class UsbPort implements Transport {
    // Keep Android's native handles at the edge so the real setup/transfer path can be replayed.
    interface Io {
        boolean claim(int id, boolean force);
        int control(int type, int request, int value, int index, byte[] bytes, int timeoutMs);
        int bulk(int address, byte[] bytes, int length, int timeoutMs);
        void release(int id);
        void close();
    }

    record Layout(int control, int data, int in, int out, int packetSize) {}

    private final Io io;
    private final Layout layout;
    private final Machine machine;
    final int productId;
    private boolean controlClaimed, dataClaimed;
    private boolean startupStopSent;

    static UsbDevice find(UsbManager manager) throws IOException {
        UsbDevice result = null;
        for (UsbDevice d : manager.getDeviceList().values()) {
            Machine type = Machine.usb(d.getVendorId(), d.getProductId());
            if (type == Machine.NONE) continue;
            // FTDI adapters are generic. Only use one granted to this app by the USB chooser.
            if (type == Machine.BIKE && !manager.hasPermission(d)) continue;
            if (result != null) throw new IOException("Connect only one controller");
            result = d;
        }
        return result;
    }

    static UsbPort open(UsbManager manager, UsbDevice device) throws IOException {
        Machine type = Machine.usb(device.getVendorId(), device.getProductId());
        if (type == Machine.NONE || type.diagnosticsOnly()) throw new IOException("Unsupported USB device");
        return open(manager, device, type);
    }

    static void checkAurora(UsbDevice device) throws IOException {
        if (!AuroraUsb.bridge(device.getVendorId(), device.getProductId())
                || device.getInterfaceCount() != 1) throw new IOException("Tread+ USB adapter changed");
        UsbInterface data = usbInterface(device, UsbConstants.USB_CLASS_VENDOR_SPEC);
        if (data.getId() != 0 || data.getEndpointCount() != 2
                || endpoint(data, UsbConstants.USB_DIR_IN).getMaxPacketSize() != 64
                || endpoint(data, UsbConstants.USB_DIR_OUT).getMaxPacketSize() != 64) {
            throw new IOException("Unexpected Tread+ USB endpoints");
        }
    }

    static UsbPort openAurora(UsbManager manager, UsbDevice device) throws IOException {
        checkAurora(device);
        if (!manager.hasPermission(device)) throw new IOException("Tread+ USB permission lost");
        return open(manager, device, Machine.AURORA);
    }

    private static UsbPort open(UsbManager manager, UsbDevice device, Machine type) throws IOException {
        boolean ftdi = type.ftdi() || type == Machine.AURORA;
        UsbInterface control = ftdi ? null : usbInterface(device, UsbConstants.USB_CLASS_COMM);
        UsbInterface data = usbInterface(device, ftdi ? UsbConstants.USB_CLASS_VENDOR_SPEC : UsbConstants.USB_CLASS_CDC_DATA);
        UsbEndpoint in = endpoint(data, UsbConstants.USB_DIR_IN);
        UsbEndpoint out = endpoint(data, UsbConstants.USB_DIR_OUT);
        Layout layout = new Layout(ftdi ? -1 : control.getId(), data.getId(),
                in.getAddress(), out.getAddress(), in.getMaxPacketSize());

        UsbDeviceConnection connection = manager.openDevice(device);
        if (connection == null) throw new IOException("Could not open " + type.label);
        Io io = new Io() {
            @Override public boolean claim(int id, boolean force) {
                return connection.claimInterface(id == layout.data ? data : control, force);
            }
            @Override public int control(int type, int request, int value, int index, byte[] bytes, int timeoutMs) {
                return connection.controlTransfer(type, request, value, index, bytes,
                        bytes == null ? 0 : bytes.length, timeoutMs);
            }
            @Override public int bulk(int address, byte[] bytes, int length, int timeoutMs) {
                return connection.bulkTransfer(address == layout.in ? in : out, bytes, length, timeoutMs);
            }
            @Override public void release(int id) {
                connection.releaseInterface(id == layout.data ? data : control);
            }
            @Override public void close() { connection.close(); }
        };
        return new UsbPort(type, layout, io, device.getProductId());
    }

    private static UsbInterface usbInterface(UsbDevice d, int kind) throws IOException {
        for (int i = 0; i < d.getInterfaceCount(); i++) {
            UsbInterface port = d.getInterface(i);
            if (port.getInterfaceClass() == kind) return port;
        }
        throw new IOException("Missing USB interface " + kind);
    }

    private static UsbEndpoint endpoint(UsbInterface port, int direction) throws IOException {
        for (int i = 0; i < port.getEndpointCount(); i++) {
            UsbEndpoint endpoint = port.getEndpoint(i);
            if (endpoint.getType() == UsbConstants.USB_ENDPOINT_XFER_BULK
                    && endpoint.getDirection() == direction) return endpoint;
        }
        throw new IOException("Missing USB bulk endpoint");
    }

    static final class Busy extends IOException {
        Busy() { super("Tread+ USB interface busy"); }
    }

    UsbPort(Machine machine, Layout layout, Io io) throws IOException {
        this(machine, layout, io, machine == Machine.TREAD ? Prism.PRODUCT : 0);
    }

    private UsbPort(Machine machine, Layout layout, Io io, int productId) throws IOException {
        this.productId = productId;
        this.machine = machine;
        this.layout = layout;
        this.io = io;
        try {
            if (layout.packetSize <= 0) throw new IOException("Invalid USB packet size");
            if (machine == Machine.AURORA) {
                if (layout.control != -1 || layout.data != 0 || layout.packetSize != 64) {
                    throw new IOException("Unexpected Tread+ FTDI interface");
                }
                if (!io.claim(layout.data, false)) throw new Busy();
                dataClaimed = true;
                // FT231X at 57,600 8N1. Do not reset the UART, assert DTR/RTS or probe the controller.
                ftdiRequest(2, 0);
                ftdiRequest(3, 0xc034); // 3 MHz / 52.125
                ftdiRequest(4, 8);
                return;
            }
            if (machine == Machine.NONE || machine.diagnosticsOnly()) throw new IOException("Unsupported USB device");
            if (!machine.ftdi()) controlClaimed = claim("control", layout.control);
            dataClaimed = claim("data", layout.data);
            if (machine.ftdi()) {
                ftdiRequest(0, 0); // Reset UART.
                ftdiRequest(2, 0); // No flow control.
                // 3 MHz / 156.25 for V1, nearest divisor to 115200 baud for FlatIron.
                ftdiRequest(3, machine == Machine.FLATIRON ? 26 : 0x809c);
                ftdiRequest(4, 8); // 8N1.
                ftdiRequest(9, 2); // Flush short replies after 2 ms.
            } else {
                int baud = machine == Machine.TREAD ? Prism.BAUD : Titan.BAUD;
                byte[] coding = ByteBuffer.allocate(7).order(ByteOrder.LITTLE_ENDIAN)
                        .putInt(baud).put((byte) 0).put((byte) 0).put((byte) 8).array();
                configure("SET_LINE_CODING", 0x21, 0x20, 0, layout.control, coding);
                configure("SET_CONTROL_LINE_STATE", 0x21, 0x22, 3, layout.control, null);
            }
        } catch (IOException | RuntimeException e) {
            close();
            throw e;
        }
    }

    private boolean claim(String name, int id) throws IOException {
        // Android may have attached its kernel serial driver to the selected controller.
        boolean ok = io.claim(id, true);
        if (!ok) throw new IOException("USB " + name + " interface busy");
        return true;
    }

    private void ftdiRequest(int request, int value) throws IOException {
        configure("FTDI", 0x40, request, value, 0, null);
    }

    private void configure(String name, int type, int request, int value, int index, byte[] bytes)
            throws IOException {
        int expected = bytes == null ? 0 : bytes.length;
        int result = io.control(type, request, value, index, bytes, Titan.TIMEOUT_MS);
        if (result != expected) throw new IOException(name + " request " + request + " returned " + result);
    }

    @Override public void write(byte[] request) throws IOException {
        if (machine == Machine.AURORA) throw new IOException("Tread+ USB cannot send arbitrary commands");
        transfer(request);
    }

    // One fixed zero-speed request. There is no USB command surface for Binder clients or workouts.
    void stopAuroraOnce() throws IOException {
        if (machine != Machine.AURORA || !dataClaimed || startupStopSent) throw new IOException("Startup stop unavailable");
        startupStopSent = true;
        transfer(new byte[]{(byte) 0xaa, 0, (byte) 172, 0, 2, 0, 0});
    }

    // Only the owner consumes decisions from the live PIN session. No arbitrary register writes.
    void applyAurora(AuroraConsole.Command command) throws IOException {
        if (machine != Machine.AURORA || !dataClaimed) throw new IOException("Tread+ USB session ended");
        int value = command.value();
        boolean valid = switch (command.kind()) {
            case LOCK -> value == 255;
            case UNLOCK, KEEP_ALIVE -> value == 1;
            case SPEED -> value > 0 && value <= 125;
            case GRADE -> value >= 0 && value <= 150;
        };
        if (!valid) throw new IOException("Invalid Tread+ request");
        switch (command.kind()) {
            case LOCK, UNLOCK, KEEP_ALIVE ->
                    transfer(new byte[]{(byte) 0xaa, 0, (byte) 214, 0, 1, (byte) value});
            case SPEED, GRADE -> {
                int offset = command.kind() == AuroraConsole.Kind.SPEED ? 172 : 194;
                transfer(new byte[]{(byte) 0xaa, 0, (byte) offset, 0, 2, 0, (byte) value});
            }
        }
    }

    private void transfer(byte[] request) throws IOException {
        int count = io.bulk(layout.out, request, request.length, Titan.TIMEOUT_MS);
        if (count != request.length) throw new IOException("Incomplete USB write");
    }

    @Override public int read(byte[] buffer, int timeoutMs) throws IOException {
        long deadline = SystemClock.elapsedRealtime() + timeoutMs;
        // Read Titan in endpoint-sized chunks so even partial 256-byte replies are observable.
        // FTDI packets each have their own two-byte modem status prefix.
        int size = machine == Machine.TREAD ? buffer.length : Math.min(buffer.length, layout.packetSize);
        while (timeoutMs > 0) {
            int count = io.bulk(layout.in, buffer, size, timeoutMs);
            if (count < 0) throw new IOException("USB timeout or disconnect");
            if (machine.ftdi() || machine == Machine.AURORA) {
                if (count < 2 || (buffer[1] & 0x1e) != 0) throw new IOException("FTDI line error");
                if (count > 2) {
                    System.arraycopy(buffer, 2, buffer, 0, count - 2);
                    return count - 2;
                }
            } else if (count > 0) {
                return count;
            }
            // A CDC zero-length packet may terminate the previous full-packet reply.
            // Keep the original deadline. Android interprets timeout=0 as an infinite wait.
            timeoutMs = (int) (deadline - SystemClock.elapsedRealtime());
        }
        return 0;
    }

    @Override public void close() {
        try {
            if (dataClaimed) {
                dataClaimed = false;
                io.release(layout.data);
            }
            if (controlClaimed) io.release(layout.control);
        } finally {
            io.close();
        }
    }
}
