package tide.platform

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import platform.Network.nw_interface_type_cellular
import platform.Network.nw_path_get_status
import platform.Network.nw_path_monitor_create
import platform.Network.nw_path_monitor_set_queue
import platform.Network.nw_path_monitor_set_update_handler
import platform.Network.nw_path_monitor_start
import platform.Network.nw_path_status_satisfied
import platform.Network.nw_path_uses_interface_type
import platform.darwin.dispatch_get_main_queue

data class Network(val online: Boolean, val cellular: Boolean)

/** The phone's connection. Create one and share it: it watches for as long as the app runs. */
class NetworkWatch {
    // Until iOS reports, assume a usable connection; requests carry their own Wi-Fi limit.
    private val mutable = MutableStateFlow(Network(online = true, cellular = false))
    val state: StateFlow<Network> = mutable.asStateFlow()
    private val monitor = nw_path_monitor_create()

    init {
        nw_path_monitor_set_queue(monitor, dispatch_get_main_queue())
        nw_path_monitor_set_update_handler(monitor) { path ->
            mutable.value = Network(
                online = nw_path_get_status(path) == nw_path_status_satisfied,
                cellular = nw_path_uses_interface_type(path, nw_interface_type_cellular),
            )
        }
        nw_path_monitor_start(monitor)
    }
}
