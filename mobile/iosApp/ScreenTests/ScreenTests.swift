import XCTest

/// Opens Tide once and photographs Home and the player. `scripts/ios-simulator.sh` leaves a paused
/// song in the queue first, so nothing is asked of YouTube Music beyond signed-out Home.
final class ScreenTests: XCTestCase {
    func testHomeAndPlayer() throws {
        let app = XCUIApplication()
        app.launch()
        let song = app.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS 'Evening tide'")).firstMatch
        XCTAssertTrue(song.waitForExistence(timeout: 60), "The saved song is not in the mini player")
        sleep(20) // Home and its covers arrive.
        try save(app, "home")

        song.tap()
        sleep(4)
        try save(app, "player")
        XCTAssertEqual(app.state, .runningForeground)
    }

    private func save(_ app: XCUIApplication, _ name: String) throws {
        let folder = try XCTUnwrap(ProcessInfo.processInfo.environment["TIDE_SHOTS"])
        try XCUIScreen.main.screenshot().pngRepresentation.write(to: URL(fileURLWithPath: "\(folder)/\(name).png"))
    }
}
