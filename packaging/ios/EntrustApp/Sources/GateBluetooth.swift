import CoreBluetooth
import Combine
import Foundation

final class GateBluetooth: NSObject, ObservableObject, CBCentralManagerDelegate {
    private static let service = CBUUID(string: "6F51E440-5FD8-4A5D-AA96-D136A89D0201")
    @Published private(set) var active = false
    @Published private(set) var notice = ""
    private var manager: CBCentralManager?
    private var receive: ((String) -> Bool)?

    func start(receive: @escaping (String) -> Bool) {
        self.receive = receive
        active = true
        notice = "가까운 입구를 찾고 있어요. 입구 QR을 직접 읽을 수도 있어요."
        if let manager { centralManagerDidUpdateState(manager) }
        else { manager = CBCentralManager(delegate: self, queue: .main) }
    }

    func stop() {
        manager?.stopScan()
        receive = nil
        active = false
        notice = ""
    }

    func centralManagerDidUpdateState(_ central: CBCentralManager) {
        guard active else { return }
        switch central.state {
        case .poweredOn:
            central.scanForPeripherals(withServices: [Self.service])
        case .unknown, .resetting:
            break
        default:
            stop()
            notice = "블루투스를 쓸 수 없어요. 입구 QR을 직접 읽어 주세요."
        }
    }

    func centralManager(_ central: CBCentralManager, didDiscover peripheral: CBPeripheral,
                        advertisementData: [String: Any], rssi RSSI: NSNumber) {
        guard active, let services = advertisementData[CBAdvertisementDataServiceDataKey] as? [CBUUID: Data],
              let data = services[Self.service], (60...280).contains(data.count),
              let text = String(data: data, encoding: .utf8), receive?(text) == true else { return }
        stop()
    }
}
