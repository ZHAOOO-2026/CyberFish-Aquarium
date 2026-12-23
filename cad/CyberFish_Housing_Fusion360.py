# CyberFish compact enclosure generator for Autodesk Fusion 360.
# Run from Utilities > Add-ins > Scripts and Add-ins > Scripts > +.
# All dimensions in this block are millimeters and can be edited before running.

import adsk.core
import adsk.fusion
import math
import os
import traceback


P = {
    # Generic 1.54 in ST7789 module; board is the long rectangle on the lid.
    "lcd_pcb_x": 32.0,
    "lcd_pcb_y": 43.72,
    "lcd_active": 27.72,
    "lcd_clearance": 0.35,
    "lcd_recess": 1.8,
    # ESP32-C3 SuperMini board and USB-C connector, connector points to rear.
    "c3_board_x": 18.0,
    "c3_board_y": 22.5,
    "c3_port_w": 10.5,
    "c3_port_h": 4.8,
    # Right-angle triangular prism. Two 30 mm legs, 30 mm extrusion length.
    "prism_leg_x": 30.0,
    "prism_leg_y": 30.0,
    "prism_length": 30.0,
    "prism_clearance": 0.45,
    # Printed shell.
    "case_x": 68.0,
    "case_y": 62.0,
    "case_z": 22.0,
    "wall": 3.2,
    "roof": 2.8,
    "floor_lid_gap": 0.25,
    "prism_rail_h": 3.0,
    "prism_rail_w": 2.2,
}


def _pt(x_mm, y_mm, z_mm=0.0):
    return adsk.core.Point3D.create(x_mm / 10.0, y_mm / 10.0, z_mm / 10.0)


def _offset_plane(component, base_plane, offset_mm):
    plane_input = component.constructionPlanes.createInput()
    plane_input.setByOffset(base_plane, adsk.core.ValueInput.createByString(f"{offset_mm} mm"))
    return component.constructionPlanes.add(plane_input)


def _rect(sketch, x0, y0, x1, y1):
    return sketch.sketchCurves.sketchLines.addTwoPointRectangle(_pt(x0, y0), _pt(x1, y1))


def _polygon(sketch, points):
    lines = sketch.sketchCurves.sketchLines
    for i, a in enumerate(points):
        b = points[(i + 1) % len(points)]
        lines.addByTwoPoints(_pt(a[0], a[1]), _pt(b[0], b[1]))


def _extrude(component, sketch, distance_mm, operation, flipped=False, target_body=None):
    if sketch.profiles.count == 0:
        raise RuntimeError("No closed profile in generated sketch")
    extrudes = component.features.extrudeFeatures
    profile = sketch.profiles.item(0)
    last_error = None
    directions = (flipped, not flipped) if operation == adsk.fusion.FeatureOperations.CutFeatureOperation else (flipped,)
    for direction in directions:
        feature_input = extrudes.createInput(profile, operation)
        feature_input.setDistanceExtent(False, adsk.core.ValueInput.createByString(f"{distance_mm} mm"))
        feature_input.isDirectionFlipped = direction
        if target_body:
            participants = adsk.core.ObjectCollection.create()
            participants.add(target_body)
            feature_input.participantBodies = participants
        try:
            feature = extrudes.add(feature_input)
            sketch.isVisible = False
            return feature
        except Exception as error:
            last_error = error
    raise RuntimeError(f"Extrude/cut failed in both directions: {last_error}")


def _rectangle_body(component, name, x, y, width, depth, z0, height):
    sketch = component.sketches.add(_offset_plane(component, component.xYConstructionPlane, z0))
    _rect(sketch, x - width / 2, y - depth / 2, x + width / 2, y + depth / 2)
    body = _extrude(component, sketch, height, adsk.fusion.FeatureOperations.NewBodyFeatureOperation).bodies.item(0)
    body.name = name
    return body


def _cut_port_on_rear(component, shell_body):
    # Find the outside planar rear face rather than relying on a fragile sketch-plane offset.
    target_face = None
    for face in shell_body.faces:
        plane = adsk.core.Plane.cast(face.geometry)
        if not plane:
            continue
        point = face.pointOnFace
        if plane.normal.y > 0.9 and point.y * 10.0 > P["case_y"] / 2.0 - 0.2:
            target_face = face
            break
    if not target_face:
        raise RuntimeError("Could not find rear wall for the USB-C opening")
    sketch = component.sketches.add(target_face)
    yc = target_face.pointOnFace.y * 10.0
    port_z = P["case_z"] - P["roof"] - 1.0
    a = sketch.modelToSketchSpace(_pt(-P["c3_port_w"] / 2, yc, port_z - P["c3_port_h"] / 2))
    b = sketch.modelToSketchSpace(_pt(P["c3_port_w"] / 2, yc, port_z + P["c3_port_h"] / 2))
    sketch.sketchCurves.sketchLines.addTwoPointRectangle(a, b)
    feature_input = component.features.extrudeFeatures.createInput(
        sketch.profiles.item(0), adsk.fusion.FeatureOperations.CutFeatureOperation)
    feature_input.setDistanceExtent(False, adsk.core.ValueInput.createByString("6 mm"))
    feature_input.isDirectionFlipped = True
    component.features.extrudeFeatures.add(feature_input)
    sketch.isVisible = False


def _build(component):
    w, d, h, wall, roof = (P[k] for k in ("case_x", "case_y", "case_z", "wall", "roof"))
    base = component.sketches.add(component.xYConstructionPlane)
    _rect(base, -w / 2, -d / 2, w / 2, d / 2)
    shell = _extrude(component, base, h, adsk.fusion.FeatureOperations.NewBodyFeatureOperation).bodies.item(0)
    shell.name = "Case shell · open underside"

    # Hollow the body from below so the electronics can be assembled through the open bottom.
    cavity = component.sketches.add(component.xYConstructionPlane)
    _rect(cavity, -w / 2 + wall, -d / 2 + wall, w / 2 - wall, d / 2 - wall)
    _extrude(component, cavity, h - roof, adsk.fusion.FeatureOperations.CutFeatureOperation, target_body=shell)

    top = _offset_plane(component, component.xYConstructionPlane, h)
    lcd_y = -5.0
    pcb_x = P["lcd_pcb_x"] + 2 * P["lcd_clearance"]
    pcb_y = P["lcd_pcb_y"] + 2 * P["lcd_clearance"]
    lcd = component.sketches.add(top)
    _rect(lcd, -pcb_x / 2, lcd_y - pcb_y / 2, pcb_x / 2, lcd_y + pcb_y / 2)
    _extrude(component, lcd, P["lcd_recess"], adsk.fusion.FeatureOperations.CutFeatureOperation, True, shell)

    aperture = component.sketches.add(top)
    a = P["lcd_active"] + 0.5
    _rect(aperture, -a / 2, lcd_y - a / 2, a / 2, lcd_y + a / 2)
    _extrude(component, aperture, h + 0.5, adsk.fusion.FeatureOperations.CutFeatureOperation, True, shell)

    # Four little retaining ledges overlap the PCB edge without covering the active LCD.
    ledge_z = h - P["lcd_recess"]
    for x in (-pcb_x / 2 + 3.0, pcb_x / 2 - 3.0):
        for y in (lcd_y - pcb_y / 2 + 3.0, lcd_y + pcb_y / 2 - 3.0):
            _rectangle_body(component, "LCD retaining nib", x, y, 4.0, 4.0, ledge_z, 1.1)

    # Right-triangle prism location: two legs sit just outside the active display window.
    leg_x = P["prism_leg_x"] + P["prism_clearance"]
    leg_y = P["prism_leg_y"] + P["prism_clearance"]
    rail = P["prism_rail_w"]
    ox, oy = -leg_x / 2, lcd_y - leg_y / 2
    triangle_edges = [
        [(ox, oy - rail / 2), (ox + leg_x, oy - rail / 2), (ox + leg_x, oy + rail / 2), (ox, oy + rail / 2)],
        [(ox - rail / 2, oy), (ox + rail / 2, oy), (ox + rail / 2, oy + leg_y), (ox - rail / 2, oy + leg_y)],
    ]
    # Hypotenuse strip, offset outward from the 30 x 30 right-triangle footprint.
    length = math.hypot(leg_x, leg_y)
    nx, ny = leg_y / length * rail / 2, leg_x / length * rail / 2
    p0, p1 = (ox + leg_x, oy), (ox, oy + leg_y)
    triangle_edges.append([(p0[0] + nx, p0[1] + ny), (p1[0] + nx, p1[1] + ny),
                           (p1[0] - nx, p1[1] - ny), (p0[0] - nx, p0[1] - ny)])
    for index, points in enumerate(triangle_edges):
        sk = component.sketches.add(top)
        _polygon(sk, points)
        _extrude(component, sk, P["prism_rail_h"], adsk.fusion.FeatureOperations.NewBodyFeatureOperation)

    # SuperMini carrier rails hang from the inner roof; USB-C points through the rear wall.
    inner_roof = h - roof
    board_y = 14.0
    rail_z = inner_roof - 2.6
    for x in (-P["c3_board_x"] / 2 - 1.1, P["c3_board_x"] / 2 + 1.1):
        _rectangle_body(component, "C3 board slide rail", x, board_y, 1.4, P["c3_board_y"] - 2.0, rail_z, 2.6)
    _cut_port_on_rear(component, shell)

    # A separate friction-fit underside cover, printable flat on the bed.
    lid_w = w - 2 * wall - 0.35
    lid_d = d - 2 * wall - 0.35
    _rectangle_body(component, "Removable underside cover", 0, 0, lid_w, lid_d, -2.0, 2.0)


def run(context):
    ui = None
    try:
        app = adsk.core.Application.get()
        ui = app.userInterface
        doc = app.documents.add(adsk.core.DocumentTypes.FusionDesignDocumentType)
        design = adsk.fusion.Design.cast(app.activeProduct)
        root = design.rootComponent
        occurrence = root.occurrences.addNewComponent(adsk.core.Matrix3D.create())
        component = occurrence.component
        component.name = "CyberFish prism housing"
        _build(component)

        folder = os.path.dirname(os.path.abspath(__file__))
        step_path = os.path.join(folder, "CyberFish_Housing.step")
        stl_path = os.path.join(folder, "CyberFish_Housing.stl")
        manager = design.exportManager
        manager.execute(manager.createSTEPExportOptions(step_path, component))
        manager.execute(manager.createSTLExportOptions(component, stl_path))
        try:
            doc.saveAs("CyberFish_Housing", folder, "Parametric 3D-printed enclosure for ST7789, C3 SuperMini and right-angle prism", "CyberFish")
        except Exception:
            # Some Fusion builds require a first manual Save As; STEP/STL are still exported.
            pass
        ui.messageBox("CyberFish 外壳模型已生成。\n\n已导出 STEP 和 STL 到 cad 文件夹。\n" +
                      "运行参数位于脚本顶部 P 字典，可按实物调整间隙后重新运行。")
    except Exception:
        if ui:
            ui.messageBox("生成模型失败：\n" + traceback.format_exc())

