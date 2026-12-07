import SwiftUI
import UIKit

/// Apple HIG translucent frosted-glass PTZ dock for iPhone & iPad.
/// - Landscape / iPad wide screens: side-by-side trailing dock so live video is never occluded.
/// - Portrait phones: compact thumb-friendly bottom dock directly beneath the live video.
/// - Deadman safety: press-and-hold D-pad combines DragGesture(minimumDistance: 0) with
///   @GestureState so release, cancellation, disable, or view removal ALWAYS sends stop.
struct PtzControlDockView: View {
    let caps: EffectivePtzCaps
    let ptzState: PtzUIState
    let isOwner: Bool
    let isLandscapeDock: Bool
    let onStartMove: (PtzDirection, Double) -> Void
    let onStopMove: () -> Void
    let onStopMoveIfActive: () -> Void
    let onHome: (Double) -> Void
    let onSetHome: () -> Void
    let onPresetGoto: (Int, Double) -> Void
    let onPresetSet: (Int) -> Void
    let onPresetRemove: (Int) -> Void
    let onCalibrate: () -> Void
    let onCalibrateAbort: () -> Void
    let onClose: () -> Void

    @State private var speed: PtzSpeed = .normal
    @State private var saveSlotMode: Bool = false
    @State private var deletePresetMode: Bool = false
    @State private var showCalibrateConfirm: Bool = false

    private let dockBlue = Color(red: 0.04, green: 0.518, blue: 1.0)
    private let cardSurface = Color(red: 0.12, green: 0.13, blue: 0.17)
    private let hairline = Color.white.opacity(0.16)

    var body: some View {
        Group {
            if isLandscapeDock {
                ScrollView(.vertical, showsIndicators: false) {
                    dockContent
                }
                .frame(width: 288)
                .frame(maxHeight: .infinity)
            } else {
                dockContent
                    .frame(maxWidth: .infinity)
            }
        }
        .background(
            ZStack {
                Color(red: 0.08, green: 0.09, blue: 0.12).opacity(0.92)
                Rectangle().fill(.ultraThinMaterial)
            }
        )
        .clipShape(
            RoundedRectangle(
                cornerRadius: isLandscapeDock ? 0 : 20,
                style: .continuous
            )
        )
        .overlay(
            RoundedRectangle(
                cornerRadius: isLandscapeDock ? 0 : 20,
                style: .continuous
            )
            .stroke(hairline, lineWidth: 0.5)
        )
        .environment(\.colorScheme, .dark)
        .onDisappear {
            onStopMoveIfActive()
        }
        .confirmationDialog(
            "Calibrate PTZ Motors?",
            isPresented: $showCalibrateConfirm,
            titleVisibility: .visible
        ) {
            Button("Calibrate") {
                onCalibrate()
            }
            Button("Cancel", role: .cancel) {}
        } message: {
            Text("The camera will sweep its full pan and tilt range to recalibrate home limits. Manual control is paused until calibration completes.")
        }
    }

    private var dockContent: some View {
        VStack(alignment: .leading, spacing: 10) {
            headerRow

            if let notice = ptzState.statusNotice, !notice.isEmpty {
                Text(notice)
                    .font(.caption.weight(.medium))
                    .foregroundColor(ptzState.noticeIsError ? Color(red: 1.0, green: 0.41, blue: 0.38) : .green)
                    .lineLimit(2)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(.horizontal, 10)
                    .padding(.vertical, 6)
                    .background(
                        RoundedRectangle(cornerRadius: 10, style: .continuous)
                            .fill(ptzState.noticeIsError ? Color.red.opacity(0.22) : Color.green.opacity(0.18))
                    )
            }

            if isLandscapeDock {
                HStack {
                    Spacer()
                    circularDPad(diameter: 176)
                    Spacer()
                }
                stopPill
                speedSegmentedBar
            } else {
                HStack(alignment: .center, spacing: 12) {
                    circularDPad(diameter: 152)
                    VStack(alignment: .leading, spacing: 10) {
                        stopPill
                        Text("Speed")
                            .font(.caption2.weight(.semibold))
                            .foregroundColor(.secondary)
                        speedSegmentedBar
                    }
                    .frame(maxWidth: .infinity)
                }
            }

            if caps.presetsCount > 0 {
                presetsSection
            }

            if isOwner && (caps.setHome || caps.calibrate) {
                ownerActionsRow
            }
        }
        .padding(.horizontal, 14)
        .padding(.vertical, 12)
    }

    private var headerRow: some View {
        HStack(spacing: 8) {
            Text("PTZ")
                .font(.subheadline.bold())
                .foregroundColor(.white)

            if ptzState.calibrating {
                Text("Calibrating…")
                    .font(.caption2.bold())
                    .foregroundColor(.yellow)
                    .padding(.horizontal, 8)
                    .padding(.vertical, 3)
                    .background(Color.yellow.opacity(0.2))
                    .clipShape(Capsule())
            } else if let pos = ptzState.formattedPosition {
                Text(pos)
                    .font(.caption2.monospaced())
                    .foregroundColor(Color.white.opacity(0.86))
                    .lineLimit(1)
                    .padding(.horizontal, 8)
                    .padding(.vertical, 3)
                    .background(Color.white.opacity(0.1))
                    .clipShape(Capsule())
            } else {
                Text("Hold to pan & tilt")
                    .font(.caption2)
                    .foregroundColor(.secondary)
                    .lineLimit(1)
            }

            Spacer()

            Button(action: {
                onStopMoveIfActive()
                onClose()
            }) {
                Image(systemName: "xmark")
                    .font(.system(size: 13, weight: .semibold))
                    .foregroundColor(.secondary)
                    .frame(width: 28, height: 28)
                    .background(Color.white.opacity(0.08))
                    .clipShape(Circle())
            }
        }
    }

    private func circularDPad(diameter: CGFloat) -> some View {
        let padSize = max(46, diameter * 0.30)
        let centerSize = max(44, diameter * 0.29)
        let controlsEnabled = !ptzState.calibrating
        let homeEnabled = caps.home && !ptzState.calibrating

        return ZStack {
            Circle()
                .fill(Color(red: 0.11, green: 0.12, blue: 0.16).opacity(0.9))
                .overlay(Circle().stroke(Color.white.opacity(0.18), lineWidth: 1))

            VStack {
                PtzDPadButton(
                    direction: .up,
                    systemImage: "chevron.up",
                    label: "Tilt Up",
                    size: padSize,
                    isActive: ptzState.activeDir == .up,
                    enabled: controlsEnabled,
                    onStartMove: { dir in onStartMove(dir, speed.rawValue) },
                    onStopMove: onStopMove
                )
                Spacer()
                PtzDPadButton(
                    direction: .down,
                    systemImage: "chevron.down",
                    label: "Tilt Down",
                    size: padSize,
                    isActive: ptzState.activeDir == .down,
                    enabled: controlsEnabled,
                    onStartMove: { dir in onStartMove(dir, speed.rawValue) },
                    onStopMove: onStopMove
                )
            }
            .padding(6)

            HStack {
                PtzDPadButton(
                    direction: .left,
                    systemImage: "chevron.left",
                    label: "Pan Left",
                    size: padSize,
                    isActive: ptzState.activeDir == .left,
                    enabled: controlsEnabled,
                    onStartMove: { dir in onStartMove(dir, speed.rawValue) },
                    onStopMove: onStopMove
                )
                Spacer()
                PtzDPadButton(
                    direction: .right,
                    systemImage: "chevron.right",
                    label: "Pan Right",
                    size: padSize,
                    isActive: ptzState.activeDir == .right,
                    enabled: controlsEnabled,
                    onStartMove: { dir in onStartMove(dir, speed.rawValue) },
                    onStopMove: onStopMove
                )
            }
            .padding(6)

            Button(action: {
                UIImpactFeedbackGenerator(style: .light).impactOccurred()
                onHome(max(0.6, speed.rawValue))
            }) {
                Image(systemName: "house.fill")
                    .font(.system(size: 16, weight: .semibold))
                    .foregroundColor(homeEnabled ? .white : Color.white.opacity(0.32))
                    .frame(width: centerSize, height: centerSize)
                    .background(Circle().fill(homeEnabled ? Color(red: 0.17, green: 0.19, blue: 0.24) : Color(red: 0.11, green: 0.12, blue: 0.16)))
                    .overlay(Circle().stroke(Color.white.opacity(0.22), lineWidth: 0.75))
            }
            .disabled(!homeEnabled)
            .accessibilityLabel("PTZ Home")
        }
        .frame(width: diameter, height: diameter)
    }

    private var stopPill: some View {
        Button(action: {
            UIImpactFeedbackGenerator(style: .medium).impactOccurred()
            onStopMove()
        }) {
            HStack(spacing: 6) {
                Image(systemName: "stop.fill")
                    .font(.system(size: 12, weight: .bold))
                Text("Stop")
                    .font(.footnote.bold())
            }
            .foregroundColor(Color(red: 1.0, green: 0.41, blue: 0.38))
            .frame(maxWidth: .infinity)
            .frame(height: 36)
            .background(Color.red.opacity(0.22))
            .clipShape(Capsule())
            .overlay(Capsule().stroke(Color.red.opacity(0.45), lineWidth: 0.75))
        }
    }

    private var speedSegmentedBar: some View {
        HStack(spacing: 2) {
            ForEach(PtzSpeed.allCases) { option in
                let active = option == speed
                Button(action: { speed = option }) {
                    Text(option.label)
                        .font(.caption.weight(active ? .semibold : .medium))
                        .foregroundColor(active ? .white : .secondary)
                        .frame(maxWidth: .infinity)
                        .padding(.vertical, 6)
                        .background(
                            RoundedRectangle(cornerRadius: 8, style: .continuous)
                                .fill(active ? dockBlue : Color.clear)
                        )
                }
            }
        }
        .padding(3)
        .background(
            RoundedRectangle(cornerRadius: 11, style: .continuous)
                .fill(Color(red: 0.14, green: 0.15, blue: 0.19))
        )
    }

    private var presetsSection: some View {
        let presetByToken = Dictionary(
            ptzState.presets.map { ($0.token, $0) },
            uniquingKeysWith: { _, latest in latest }
        )
        let controlsEnabled = !ptzState.calibrating

        return VStack(alignment: .leading, spacing: 6) {
            HStack(spacing: 6) {
                Text(saveSlotMode ? "Save to Slot" : "Presets")
                    .font(.caption2.weight(.semibold))
                    .foregroundColor(.secondary)

                Spacer()

                if isOwner {
                    Button(action: {
                        saveSlotMode.toggle()
                        if saveSlotMode { deletePresetMode = false }
                    }) {
                        HStack(spacing: 3) {
                            Image(systemName: saveSlotMode ? "xmark" : "plus")
                                .font(.system(size: 10, weight: .bold))
                            Text(saveSlotMode ? "Cancel" : "Save")
                                .font(.caption2.bold())
                        }
                        .foregroundColor(.white)
                        .padding(.horizontal, 9)
                        .padding(.vertical, 4)
                        .background(saveSlotMode ? dockBlue : Color.white.opacity(0.12))
                        .clipShape(Capsule())
                    }
                    .disabled(!controlsEnabled)

                    if !ptzState.presets.isEmpty && !saveSlotMode {
                        Button(action: {
                            deletePresetMode.toggle()
                            if deletePresetMode { saveSlotMode = false }
                        }) {
                            HStack(spacing: 3) {
                                Image(systemName: "trash")
                                    .font(.system(size: 10, weight: .semibold))
                                if deletePresetMode {
                                    Text("Done").font(.caption2.bold())
                                }
                            }
                            .foregroundColor(deletePresetMode ? Color(red: 1.0, green: 0.41, blue: 0.38) : .secondary)
                            .padding(.horizontal, 8)
                            .padding(.vertical, 4)
                            .background(deletePresetMode ? Color.red.opacity(0.24) : Color.white.opacity(0.12))
                            .clipShape(Capsule())
                        }
                        .disabled(!controlsEnabled)
                    }
                }
            }

            if saveSlotMode {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 6) {
                        ForEach(1...caps.presetsCount, id: \.self) { slot in
                            let occupied = presetByToken[slot] != nil
                            Button(action: {
                                saveSlotMode = false
                                onPresetSet(slot)
                            }) {
                                HStack(spacing: 4) {
                                    Text("P\(slot)")
                                        .font(.caption.bold())
                                    if occupied {
                                        Circle()
                                            .fill(dockBlue)
                                            .frame(width: 5, height: 5)
                                    }
                                }
                                .foregroundColor(.white)
                                .padding(.horizontal, 12)
                                .padding(.vertical, 7)
                                .background(occupied ? dockBlue.opacity(0.32) : cardSurface)
                                .clipShape(Capsule())
                                .overlay(Capsule().stroke(occupied ? dockBlue : hairline, lineWidth: 0.75))
                            }
                            .disabled(!controlsEnabled)
                        }
                    }
                }
            } else if ptzState.presets.isEmpty {
                Text(isOwner ? "No presets yet — tap + Save to store P1–P\(caps.presetsCount)" : "No presets saved")
                    .font(.caption)
                    .foregroundColor(.secondary)
            } else {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 6) {
                        ForEach(ptzState.presets) { preset in
                            let isDefaultName = preset.name.lowercased() == "preset \(preset.token)"
                            let chipLabel = (!preset.name.isEmpty && !isDefaultName)
                                ? "P\(preset.token) · \(preset.name)"
                                : "P\(preset.token)"
                            Button(action: {
                                if deletePresetMode {
                                    onPresetRemove(preset.token)
                                    if ptzState.presets.count <= 1 {
                                        deletePresetMode = false
                                    }
                                } else {
                                    onPresetGoto(preset.token, max(0.6, speed.rawValue))
                                }
                            }) {
                                HStack(spacing: 4) {
                                    Text(chipLabel)
                                        .font(.caption.bold())
                                        .lineLimit(1)
                                    if deletePresetMode {
                                        Image(systemName: "xmark")
                                            .font(.system(size: 10, weight: .bold))
                                    }
                                }
                                .foregroundColor(deletePresetMode ? Color(red: 1.0, green: 0.41, blue: 0.38) : .white)
                                .padding(.horizontal, 12)
                                .padding(.vertical, 7)
                                .background(deletePresetMode ? Color.red.opacity(0.22) : Color(red: 0.15, green: 0.17, blue: 0.22))
                                .clipShape(Capsule())
                                .overlay(Capsule().stroke(deletePresetMode ? Color.red.opacity(0.5) : hairline, lineWidth: 0.75))
                            }
                            .disabled(!controlsEnabled)
                        }
                    }
                }
            }
        }
    }

    private var ownerActionsRow: some View {
        HStack(spacing: 8) {
            if caps.setHome {
                Button(action: onSetHome) {
                    HStack(spacing: 5) {
                        Image(systemName: "scope")
                            .font(.system(size: 12, weight: .semibold))
                        Text("Set Home")
                            .font(.caption.bold())
                            .lineLimit(1)
                    }
                    .foregroundColor(ptzState.calibrating ? Color.white.opacity(0.35) : .white)
                    .frame(maxWidth: .infinity)
                    .frame(height: 34)
                    .background(cardSurface)
                    .clipShape(Capsule())
                    .overlay(Capsule().stroke(hairline, lineWidth: 0.5))
                }
                .disabled(ptzState.calibrating)
            }

            if caps.calibrate {
                if ptzState.calibrating {
                    Button(action: onCalibrateAbort) {
                        HStack(spacing: 5) {
                            Image(systemName: "stop.fill")
                                .font(.system(size: 11, weight: .bold))
                            Text("Abort Cal")
                                .font(.caption.bold())
                                .lineLimit(1)
                        }
                        .foregroundColor(Color(red: 1.0, green: 0.41, blue: 0.38))
                        .frame(maxWidth: .infinity)
                        .frame(height: 34)
                        .background(Color.red.opacity(0.22))
                        .clipShape(Capsule())
                        .overlay(Capsule().stroke(Color.red.opacity(0.45), lineWidth: 0.75))
                    }
                } else {
                    Button(action: { showCalibrateConfirm = true }) {
                        HStack(spacing: 5) {
                            Image(systemName: "gyroscope")
                                .font(.system(size: 12, weight: .semibold))
                            Text("Calibrate")
                                .font(.caption.bold())
                                .lineLimit(1)
                        }
                        .foregroundColor(.white)
                        .frame(maxWidth: .infinity)
                        .frame(height: 34)
                        .background(cardSurface)
                        .clipShape(Capsule())
                        .overlay(Capsule().stroke(hairline, lineWidth: 0.5))
                    }
                }
            }
        }
    }
}

private struct PtzDPadButton: View {
    let direction: PtzDirection
    let systemImage: String
    let label: String
    let size: CGFloat
    let isActive: Bool
    let enabled: Bool
    let onStartMove: (PtzDirection) -> Void
    let onStopMove: () -> Void

    @GestureState private var pressing = false
    @State private var moveSent = false

    var body: some View {
        let highlighted = pressing || isActive
        Image(systemName: systemImage)
            .font(.system(size: 19, weight: .bold))
            .foregroundColor(enabled ? .white : Color.white.opacity(0.32))
            .frame(width: size, height: size)
            .background(
                Circle().fill(
                    !enabled
                        ? Color.clear
                        : (highlighted ? Color(red: 0.04, green: 0.518, blue: 1.0) : Color.white.opacity(0.14))
                )
            )
            .scaleEffect(highlighted ? 0.90 : 1.0)
            .animation(.easeOut(duration: 0.1), value: highlighted)
            .contentShape(Circle())
            .accessibilityLabel(label)
            .gesture(
                DragGesture(minimumDistance: 0)
                    .updating($pressing) { _, state, _ in
                        state = true
                    }
            )
            .onChange(of: pressing) { active in
                if active && enabled {
                    if !moveSent {
                        moveSent = true
                        UIImpactFeedbackGenerator(style: .light).impactOccurred()
                        onStartMove(direction)
                    }
                } else if !active {
                    if moveSent {
                        moveSent = false
                        onStopMove()
                    }
                }
            }
            .onChange(of: enabled) { isNowEnabled in
                if !isNowEnabled && moveSent {
                    moveSent = false
                    onStopMove()
                }
            }
            .onDisappear {
                if moveSent {
                    moveSent = false
                    onStopMove()
                }
            }
    }
}
