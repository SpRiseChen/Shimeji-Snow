package com.group_finity.mascot.win;

import java.awt.Point;
import java.awt.GraphicsConfiguration;
import java.awt.Rectangle;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.group_finity.mascot.environment.Area;
import com.group_finity.mascot.environment.Environment;
import com.group_finity.mascot.environment.TitledArea;
import com.group_finity.mascot.environment.WindowTitleRules;
import com.group_finity.mascot.win.jna.Dwmapi;
import com.group_finity.mascot.win.jna.Gdi32;
import com.group_finity.mascot.win.jna.MONITORINFO;
import com.group_finity.mascot.win.jna.POINT;
import com.group_finity.mascot.win.jna.RECT;
import com.group_finity.mascot.win.jna.User32;
import com.sun.jna.NativeLong;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;

/**
 * Original Author: Yuki Yamada of Group Finity (http://www.group-finity.com/Shimeji/)
 * Currently developed by Shimeji-ee Group.
 */
class WindowsEnvironment extends Environment
{
    public static Area workArea = new Area();

    /** 白名单多窗口:全部可交互窗口的窗口池(插入序 = Z 序),每 tick 对账复用。 */
    private static final LinkedHashMap<Pointer, TitledArea> iePool = new LinkedHashMap<Pointer, TitledArea>( );

    /** 池的只读快照(每 tick 重建一次,供 getActiveIEs 高频读)。 */
    private static volatile List<Area> ieList = Collections.<Area>emptyList( );

    /** 无可交互窗口时的占位(与旧 activeIE 隐藏态一致:不可见,(-1,-1,0,0))。 */
    private static final TitledArea noIE = createNoIE( );

    private enum InteractionWindow { SKIP, BLOCKS_LOWER_WINDOWS, CANDIDATE }

    WindowsEnvironment( )
    {
        WindowTitleRules.reload( );
    }

    private GraphicsConfiguration cursorDevice;

    // Static like the window pool: survives an environment refresh until dispose returns them.
    private static final MovedWindowRecovery movedWindows = new MovedWindowRecovery( new MovedWindowRecovery.Desktop( )
    {
        @Override
        public MovedWindowRecovery.WindowState read( final Pointer window )
        {
            if( User32.INSTANCE.IsWindow( window ) == 0 ) return null;
            final com.sun.jna.ptr.IntByReference pid = new com.sun.jna.ptr.IntByReference( );
            final int thread = User32.INSTANCE.GetWindowThreadProcessId( window, pid );
            final RECT bounds = new RECT( );
            if( thread == 0 || User32.INSTANCE.GetWindowRect( window, bounds ) == 0 ) return null;
            return new MovedWindowRecovery.WindowState( pid.getValue( ), thread,
                    new Rectangle( bounds.left, bounds.top, bounds.Width( ), bounds.Height( ) ),
                    User32.INSTANCE.IsWindowVisible( window ) != 0
                    && User32.INSTANCE.IsIconic( window ) == 0 && User32.INSTANCE.IsZoomed( window ) == 0 );
        }

        @Override
        public boolean move( final Pointer window, final Rectangle bounds )
        {
            return User32.INSTANCE.MoveWindow( window, bounds.x, bounds.y, bounds.width, bounds.height, 1 ) != 0;
        }

        private RECT nativeRect( final Rectangle bounds )
        {
            final RECT rect = new RECT( );
            rect.left = bounds.x;
            rect.top = bounds.y;
            rect.right = bounds.x + bounds.width;
            rect.bottom = bounds.y + bounds.height;
            return rect;
        }

        @Override
        public boolean onScreen( final Rectangle bounds )
        {
            // DEFAULTTONULL=0 tests actual monitors, including gaps and negative origins.
            final Pointer monitor = User32.INSTANCE.MonitorFromRect( nativeRect( bounds ), 0 );
            return monitor != null && Pointer.nativeValue( monitor ) != 0;
        }

        @Override
        public Rectangle workArea( final Rectangle near )
        {
            final Pointer monitor = User32.INSTANCE.MonitorFromRect( nativeRect( near ), User32.MONITOR_DEFAULTTONEAREST );
            final MONITORINFO info = new MONITORINFO( );
            info.cbSize = new NativeLong( info.size( ) );
            if( monitor == null || Pointer.nativeValue( monitor ) == 0 || User32.INSTANCE.GetMonitorInfoW( monitor, info ) == 0 )
                return null;
            final RECT work = info.rcWork;
            return new Rectangle( work.left, work.top, work.Width( ), work.Height( ) );
        }
    } );
        
    private static InteractionWindow classifyWindow( final Pointer window )
    {
        if( User32.INSTANCE.IsWindowVisible( window ) == 0 )
            return InteractionWindow.SKIP;

        // DWM reports minimized or closed Metro apps as cloaked even when WS_VISIBLE is set.
        final IntByReference flags = new IntByReference( );
        final int result = Dwmapi.INSTANCE.DwmGetWindowAttribute( window, Dwmapi.DWMWA_CLOAKED, flags, Integer.BYTES );
        if( result != 0x80070057 && ( result != 0 || flags.getValue( ) != 0 ) )
            return InteractionWindow.SKIP;
        if( User32.INSTANCE.IsZoomed( window ) != 0 )
            return InteractionWindow.BLOCKS_LOWER_WINDOWS;
        return User32.INSTANCE.IsIconic( window ) == 0 ? InteractionWindow.CANDIDATE : InteractionWindow.SKIP;
    }

    private static TitledArea createNoIE( )
    {
        final TitledArea area = new TitledArea( new Rectangle( -1, -1, 0, 0 ), "" );
        area.setVisible( false );
        return area;
    }

    static String getTitle( final Pointer ie )
    {
        if( ie == null )
            return "";
        char[] title = new char[ 256 ];
        int length = User32.INSTANCE.GetWindowTextW( ie, title, title.length );
        while( length == title.length - 1 )
        {
            title = new char[ title.length * 2 ];
            length = User32.INSTANCE.GetWindowTextW( ie, title, title.length );
        }
        return new String( title, 0, length );
    }

    /**
     * 白名单多窗口:枚举收集全部可用交互窗口并对账窗口池。
     * 上方有最大化窗口时中止枚举,保留已收集的窗口。
     * 池内 TitledArea 按 HWND 复用——BorderedAction 持有的 Border→Area 引用靠它跟随窗口移动。
     */
    private static void refreshIEPool( )
    {
        final WindowTitleRules rules = WindowTitleRules.current( );
        if( !rules.hasInteractionCandidates( ) && iePool.isEmpty( ) )
            return;
        final LinkedHashMap<Pointer, TitledArea> next = new LinkedHashMap<>( );
        if( rules.hasInteractionCandidates( ) )
        {
            User32.INSTANCE.EnumWindows( ( window, data ) ->
            {
                final InteractionWindow kind = classifyWindow( window );
                if( kind != InteractionWindow.CANDIDATE )
                    return kind != InteractionWindow.BLOCKS_LOWER_WINDOWS;

                final String title = getTitle( window );
                if( !rules.allowsInteraction( title ) )
                    return true;
                final Rectangle bounds = getIERect( window );
                if( !bounds.intersects( getScreenRect( ) ) )
                    return true;

                TitledArea area = iePool.remove( window );
                if( area == null )
                    area = new TitledArea( bounds, title );
                else
                {
                    area.set( bounds );
                    area.setTitle( title );
                    area.setVisible( true );
                }
                next.put( window, area );
                return true;
            }, null );
        }

        // 池中剩余 = 本 tick 起不可用(最小化/关闭/出屏):隐藏并复位,
        // 仍被动作持有的 Border 因 Area 不可见而失锚(isOn=false),宠物自行掉落(与旧行为一致)
        for( final TitledArea stale : iePool.values( ) )
        {
            stale.setVisible( false );
            stale.set( new Rectangle( -1, -1, 0, 0 ) );
        }
        iePool.clear( );
        iePool.putAll( next );
        ieList = Collections.<Area>unmodifiableList( new ArrayList<Area>( next.values( ) ) );
    }

    private static Rectangle getIERect( Pointer ie )
    {
        final RECT out = new RECT();
        User32.INSTANCE.GetWindowRect( ie, out );
        final RECT in = new RECT();
        if( getWindowRgnBox( ie, in ) == User32.ERROR )
        {
            //log.log( Level.INFO, "getWindowRgnBox == User32.ERROR" );
            in.left = 0;
            in.top = 0;
            in.right = out.right - out.left;
            in.bottom = out.bottom - out.top;
        }
        // GetWindowRect/GetWindowRgn 为物理像素,换算回程序统一的 AWT 逻辑坐标
        final Rectangle physical = new Rectangle( out.left + in.left, out.top + in.top, in.Width( ), in.Height( ) );
        return DpiScale.toLogical( physical, DpiScale.atPhysicalRect( physical ) );
    }

    private static int getWindowRgnBox( final Pointer window, final RECT rect )
    {

        Pointer hRgn = Gdi32.INSTANCE.CreateRectRgn( 0, 0, 0, 0 );
        try
        {
            if( User32.INSTANCE.GetWindowRgn( window, hRgn ) == User32.ERROR )
            {
                return User32.ERROR;
            }
            Gdi32.INSTANCE.GetRgnBox( hRgn, rect );
            return 1;
        }
        finally
        {
            Gdi32.INSTANCE.DeleteObject( hRgn );
        }
    }

    private static boolean moveIE( final Pointer ie, final Rectangle rect )
    {

        if( ie == null || !WindowTitleRules.current( ).allowsInteraction( getTitle( ie ) ) )
        {
            return false;
        }

        final RECT out = new RECT();
        User32.INSTANCE.GetWindowRect( ie, out );
        final RECT in = new RECT();
        if( getWindowRgnBox( ie, in ) == User32.ERROR )
        {
            //log.log( Level.INFO, "getWindowRgnBox == User32.ERROR" );
            in.left = 0;
            in.top = 0;
            in.right = out.right - out.left;
            in.bottom = out.bottom - out.top;
        }

        // rect 为逻辑坐标,MoveWindow 需要物理:按该窗口所在显示器缩放换算
        final Rectangle currentPhysical = new Rectangle( out.left, out.top, out.Width( ), out.Height( ) );
        final Rectangle target = DpiScale.toPhysical( rect, DpiScale.atPhysicalRect( currentPhysical ) );

        return movedWindows.move( ie, new Rectangle( target.x - in.left, target.y - in.top,
                                    target.width + out.Width( ) - in.Width( ),
                                    target.height + out.Height( ) - in.Height( ) ) );
    }

    private static void restoreAllIEs( )
    {
        final WindowTitleRules rules = WindowTitleRules.current( );
        if( !rules.hasInteractionCandidates( ) )
            return;
        User32.INSTANCE.EnumWindows( new User32.WNDENUMPROC( )
        {
            int offset = 25;
            
            @Override
            public boolean callback( Pointer ie, Pointer data )
            {
                if( classifyWindow( ie ) == InteractionWindow.CANDIDATE
                        && rules.allowsInteraction( getTitle( ie ) )
                        && !getIERect( ie ).intersects( getScreenRect( ) ) )
                {
                    final RECT workArea = new RECT( );
                    User32.INSTANCE.SystemParametersInfoW( User32.SPI_GETWORKAREA, 0, workArea, 0 );
                    final RECT rect = new RECT( );
                    User32.INSTANCE.GetWindowRect( ie, rect );
                    
                    rect.OffsetRect( workArea.left + offset - rect.left, workArea.top + offset - rect.top );
                    User32.INSTANCE.MoveWindow( ie, rect.left, rect.top, rect.Width( ), rect.Height( ), 1 );
                    User32.INSTANCE.BringWindowToTop( ie );
                    
                    offset += 25;
                }
                
                return true;
            }
        }, null );
    }

    @Override
    public void tick()
    {
        final Point previousCursor = new Point(cursor.getX(), cursor.getY());
        final int previousDx = cursor.getDx(), previousDy = cursor.getDy();
        super.tick();
        final java.awt.PointerInfo pointer = java.awt.MouseInfo.getPointerInfo();
        final GraphicsConfiguration nextDevice = pointer != null && pointer.getDevice() != null
                ? pointer.getDevice().getDefaultConfiguration() : null;
        if (cursorDevice != null && nextDevice != null && cursorDevice.getDevice() != nextDevice.getDevice()) {
            final Point velocity = DpiScale.cursorVelocity(previousCursor, new Point(cursor.getX(), cursor.getY()),
                    new Point(previousDx, previousDy), cursorDevice, nextDevice);
            cursor.setDx(velocity.x);
            cursor.setDy(velocity.y);
        }
        cursorDevice = nextDevice;
        workArea.set( getWorkAreaRect() );

        refreshIEPool( );

        final Pointer foreground = User32.INSTANCE.GetForegroundWindow( );
        occludedArea = computeOccludedArea( foreground );
        MascotWindowLayers.refresh( WindowTitleRules.current( ), foreground );
    }

    /**
     * 前台应用窗口若整块盖住某个显示器，则该屏视为被遮挡。
     * 返回该显示器的逻辑坐标区域。非全屏、桌面和全屏白名单窗口均不产生遮挡。
     */
    static Rectangle computeOccludedArea( final Pointer fg )
    {
        if( fg == null || fg == Pointer.NULL )
            return null;

        final RECT fgRect = new RECT( );
        if( User32.INSTANCE.GetWindowRect( fg, fgRect ) == 0 )
            return null;

        // 自研 User32 绑定无 MonitorFromWindow,以前台窗口中心点等价定位所在显示器
        final POINT.ByValue centre = new POINT.ByValue( );
        centre.x = ( fgRect.left + fgRect.right ) / 2;
        centre.y = ( fgRect.top + fgRect.bottom ) / 2;
        final Pointer hMonitor = User32.INSTANCE.MonitorFromPoint( centre, User32.MONITOR_DEFAULTTONEAREST );
        if( hMonitor == null || hMonitor == Pointer.NULL )
            return null;
        final MONITORINFO info = new MONITORINFO( );
        info.cbSize = new NativeLong( info.size( ) );
        if( User32.INSTANCE.GetMonitorInfoW( hMonitor, info ) == 0 )
            return null;

        final boolean covers = fgRect.left <= info.rcMonitor.left && fgRect.top <= info.rcMonitor.top
                && fgRect.right >= info.rcMonitor.right && fgRect.bottom >= info.rcMonitor.bottom;
        if( !covers || isShellDesktopWindow( fg ) )
            return null;
        final WindowTitleRules rules = WindowTitleRules.current( );
        if( rules.hasFullscreenExceptions( ) && rules.keepsMascotsVisible( getTitle( fg ) ) )
            return null;

        final Rectangle physical = new Rectangle( info.rcMonitor.left, info.rcMonitor.top,
                info.rcMonitor.right - info.rcMonitor.left, info.rcMonitor.bottom - info.rcMonitor.top );
        return DpiScale.toLogical( physical, DpiScale.atPhysicalRect( physical ) );
    }

    private static boolean isShellDesktopWindow( final Pointer window )
    {
        final User32 user32 = User32.INSTANCE;
        final Pointer shell = user32.GetShellWindow( );
        if( shell == null )
            return false;
        if( shell.equals( window ) )
            return true;

        // Explorer can host the desktop in a separate WorkerW window.
        final char[] buffer = new char[32];
        final int length = user32.GetClassNameW( window, buffer, buffer.length );
        final String windowClass = new String( buffer, 0, length );
        if( !windowClass.equals( "WorkerW" ) && !windowClass.equals( "Progman" ) )
            return false;

        final IntByReference shellPid = new IntByReference( );
        final IntByReference windowPid = new IntByReference( );
        return user32.GetWindowThreadProcessId( shell, shellPid ) != 0
                && user32.GetWindowThreadProcessId( window, windowPid ) != 0
                && shellPid.getValue( ) == windowPid.getValue( );
    }

    @Override
    public void dispose( )
    {
        movedWindows.restore( );
    }

    /** 旧单数语义兼容:移动 Z 序最顶的交互窗口(窗口池首项)。 */
    @Override
    public void moveActiveIE( final Point point )
    {
        if( !ieList.isEmpty( ) )
            moveIE( ieList.get( 0 ), point );
    }

    @Override
    public void restoreIE()
    {
        restoreAllIEs();
    }

    @Override
    public Area getWorkArea()
    {
        return workArea;
    }

    @Override
    public Area getActiveIE()
    {
        return ieList.isEmpty( ) ? noIE : ieList.get( 0 );
    }
    
    @Override
    public String getActiveIETitle( )
    {
        return ieList.isEmpty( ) ? "" : ( (TitledArea)ieList.get( 0 ) ).getTitle( );
    }

    @Override
    public List<Area> getActiveIEs( )
    {
        return ieList;
    }

    @Override
    public String getIETitle( final Area area )
    {
        return area instanceof TitledArea ? ( (TitledArea)area ).getTitle( ) : null;
    }

    /** 按 Area 身份反查 HWND 并移动该窗口(白名单多窗口:拖/扔作用于宠物自己认领的窗口)。 */
    @Override
    public boolean moveIE( final Area area, final Point point )
    {
        if( area == null )
            return false;
        for( final Map.Entry<Pointer, TitledArea> entry : iePool.entrySet( ) )
        {
            if( entry.getValue( ) == area )
                return moveIE( entry.getKey( ), new Rectangle( point.x, point.y, area.getWidth( ), area.getHeight( ) ) );
        }
        return false;
    }
    
    private static Rectangle getWorkAreaRect( )
    {
        final java.awt.PointerInfo pointerInfo = java.awt.MouseInfo.getPointerInfo();
        final GraphicsConfiguration gc = pointerInfo != null && pointerInfo.getDevice() != null
                ? pointerInfo.getDevice().getDefaultConfiguration()
                : DpiScale.primary();
        return monitorWorkAreaAt(gc);
    }

    @Override
    public Rectangle getScreenWorkArea( final int index )
    {
        final java.awt.GraphicsDevice[] devices = java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().getScreenDevices();
        if (devices.length == 0) return super.getScreenWorkArea(index);
        return monitorWorkAreaAt(devices[Math.max(0, Math.min(devices.length - 1, index))].getDefaultConfiguration());
    }

    @Override
    public int getAdjacentScreen(int source, com.group_finity.mascot.environment.ScreenTraversal.Edge edge, double fraction) {
        return DpiScale.adjacentScreen(source, edge, fraction);
    }

    @Override
    protected com.group_finity.mascot.image.ScreenProjection.Layout createProjectionLayout() {
        return DpiScale.projectionLayout();
    }

    /** Locate the known device using its physical centre; keep its origin when converting rcWork. */
    private static Rectangle monitorWorkAreaAt(final GraphicsConfiguration gc)
    {
        final Rectangle logical = gc.getBounds();
        final MONITORINFO info = DpiScale.monitorInfo(gc);
        if (info != null) {
            final RECT work = info.rcWork;
            return DpiScale.toLogical(new Rectangle(work.left, work.top, work.Width(), work.Height()), gc);
        }
        return logical;
    }

    @Override
    public void refreshCache( )
    {
        WindowTitleRules.reload( );
    }
}
