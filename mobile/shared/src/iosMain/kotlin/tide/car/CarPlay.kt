package tide.car

import kotlinx.cinterop.ExperimentalForeignApi
import platform.CarPlay.CPInterfaceController
import tide.tideForProcess

private var screen: CarScreen? = null

/** Called by the CarPlay scene, which iOS only creates for builds signed with the CarPlay entitlement. */
@OptIn(ExperimentalForeignApi::class)
@Suppress("unused") // Called from Swift.
fun connectCar(controller: CPInterfaceController) {
    screen?.close()
    screen = with(tideForProcess) { CarScreen(RealCarStack(controller), graph, likes, network.state, sessionLoaded, scope) }
}

@Suppress("unused") // Called from Swift.
fun disconnectCar() {
    screen?.close()
    screen = null
}
