import AppKit
import CryptoKit
import Foundation
import Vision

struct Request: Decodable {
    let key: String
    let frame: Data
}

struct TextRegion: Encodable {
    let text: String
    let confidence: Float
    let bounds: [Double]
}

struct Result: Encodable {
    let width: Int
    let height: Int
    let regions: [TextRegion]
    let jpeg: Data
}

let raw = FileHandle.standardInput.readDataToEndOfFile()
let request = try JSONDecoder().decode(Request.self, from: raw)
let keyMaterial = Data(("tappin-screen-v1\n" + request.key).utf8)
let key = SymmetricKey(data: SHA256.hash(data: keyMaterial))
let imageData = try AES.GCM.open(AES.GCM.SealedBox(combined: request.frame), using: key)
guard let source = NSBitmapImageRep(data: imageData), let image = source.cgImage,
      (320...1800).contains(image.width), (400...2400).contains(image.height) else {
    exit(2)
}

let recognition = VNRecognizeTextRequest()
recognition.recognitionLevel = .accurate
let languages = try recognition.supportedRecognitionLanguages()
recognition.recognitionLanguages = ["ko-KR", "en-US"].filter(languages.contains)
recognition.usesLanguageCorrection = false
try VNImageRequestHandler(cgImage: image, orientation: .up).perform([recognition])
let regions = (recognition.results ?? []).compactMap { item -> TextRegion? in
    guard let candidate = item.topCandidates(1).first else { return nil }
    let rect = item.boundingBox
    return TextRegion(text: candidate.string, confidence: candidate.confidence,
                      bounds: [rect.minX, 1 - rect.maxY, rect.width, rect.height])
}
let result = Result(width: image.width, height: image.height, regions: regions, jpeg: imageData)
try FileHandle.standardOutput.write(contentsOf: JSONEncoder().encode(result))
