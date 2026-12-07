import SwiftUI

/// Dynamic UDCP v1 device controls & telemetry strip for iPhone & iPad.
/// Renders only the controls supported by the active device's `device_caps` and permitted by scope.
struct DeviceControlsBarView: View {
    let caps: UdcpDeviceCaps?
    let state: UdcpDeviceState?
    let liveEvents: [UdcpCamEvent]
    let canControl: Bool
    let isOwner: Bool
    let notice: String?
    let noticeIsError: Bool
    let onSendControl: (String, [String: Any]) -> Void

    var body: some View {
        if caps == nil && liveEvents.isEmpty {
            EmptyView()
        } else {
            VStack(alignment: .leading, spacing: 8) {
                if let caps {
                    HStack(spacing: 8) {
                        Text("\(UdcpProtocol.deviceClassLabel(caps.deviceClass)) · \(caps.model.isEmpty ? caps.platform : caps.model)")
                            .font(.caption.weight(.semibold))
                            .foregroundColor(.white)
                        if let pct = state?.batteryPct {
                            Text("Bat \(pct)%\(state?.charging == true ? " ⚡" : "")")
                                .font(.caption2.weight(.medium))
                                .foregroundColor(pct <= 20 ? .yellow : .green)
                        }
                        if let lte = state?.lteRssi {
                            Text("4G \(lte) dBm")
                                .font(.caption2.weight(.medium))
                                .foregroundColor(.cyan)
                        } else if let rssi = state?.wifiRssi {
                            Text("Wi-Fi \(rssi) dBm")
                                .font(.caption2)
                                .foregroundColor(.secondary)
                        }
                    }

                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 6) {
                            if canControl && caps.controls.chime {
                                ctrlButton("Ring Chime", tint: .blue) { onSendControl("chime", [:]) }
                            }
                            if canControl && caps.controls.floodlight {
                                let nextOn = !(state?.floodlight ?? false)
                                ctrlButton(nextOn ? "Floodlight ON" : "Floodlight OFF", tint: nextOn ? .blue : Color(.systemGray3)) {
                                    onSendControl("floodlight", ["on": nextOn])
                                }
                            }
                            if canControl && caps.controls.siren {
                                let nextS = !(state?.siren ?? false)
                                ctrlButton(nextS ? "Siren 10s" : "Stop Siren", tint: nextS ? .red : Color(.systemGray3)) {
                                    onSendControl("siren", ["on": nextS, "duration_sec": 10])
                                }
                            }
                            if canControl && !caps.controls.irMode.isEmpty {
                                ForEach(caps.controls.irMode, id: \.self) { m in
                                    ctrlButton("IR \(m.uppercased())", tint: state?.irMode == m ? .blue : Color(.systemGray3)) {
                                        onSendControl("ir_mode", ["mode": m])
                                    }
                                }
                            }
                            if canControl && caps.controls.aiDetect {
                                let nextAi = !(state?.aiDetect ?? true)
                                ctrlButton(nextAi ? "Enable AI" : "Pause AI", tint: Color(.systemGray3)) {
                                    onSendControl("ai_detect", ["enabled": nextAi])
                                }
                            }
                            if isOwner && caps.controls.speakIp {
                                ctrlButton("Speak IP", tint: Color(.systemGray3)) {
                                    onSendControl("speak_ip", ["action": "now"])
                                }
                            }
                            if isOwner && caps.controls.bleSetup {
                                ctrlButton("BLE Setup", tint: Color(.systemGray3)) {
                                    onSendControl("ble_setup", ["on": true])
                                }
                            }
                            if isOwner && caps.controls.reboot {
                                ctrlButton("Reboot", tint: .red) {
                                    onSendControl("reboot", [:])
                                }
                            }
                        }
                    }
                }

                if let notice, !notice.isEmpty {
                    Text(notice)
                        .font(.caption2.weight(.medium))
                        .foregroundColor(noticeIsError ? .red : .green)
                }

                if let ev = liveEvents.first {
                    Text("Event: \(ev.event.uppercased())\(ev.detail.isEmpty ? "" : " — \(ev.detail)")")
                        .font(.caption2.weight(.semibold))
                        .foregroundColor(.yellow)
                }
            }
            .padding(10)
            .background(Color(red: 0.08, green: 0.09, blue: 0.12).opacity(0.92))
            .clipShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
            .overlay(RoundedRectangle(cornerRadius: 14, style: .continuous).stroke(Color.white.opacity(0.16), lineWidth: 0.5))
        }
    }

    private func ctrlButton(_ title: String, tint: Color, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(title)
                .font(.caption.weight(.medium))
                .foregroundColor(.white)
                .padding(.horizontal, 10)
                .padding(.vertical, 6)
                .background(tint)
                .clipShape(RoundedRectangle(cornerRadius: 9, style: .continuous))
        }
    }
}
