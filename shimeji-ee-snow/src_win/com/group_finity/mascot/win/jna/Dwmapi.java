package com.group_finity.mascot.win.jna;

import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.win32.StdCallLibrary;

/**
 * Wraps up Dwmapi to get access to the new Cloaked variable.
 * 
 * Visit kilkakon.com/shimeji for updates
 * @author Kilkakon
 */
public interface Dwmapi extends StdCallLibrary
{
    Dwmapi INSTANCE = Native.load( "Dwmapi", Dwmapi.class );
    
    int DWMWA_CLOAKED = 14;
    int DWMWA_EXTENDED_FRAME_BOUNDS = 9;
    
    int DwmGetWindowAttribute( Pointer hwnd, int dwAttribute, RECT bounds, int cbAttribute );
    int DwmGetWindowAttribute( Pointer hwnd, int dwAttribute, IntByReference value, int cbAttribute );
}
