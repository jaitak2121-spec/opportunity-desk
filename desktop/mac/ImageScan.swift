import Foundation
import ImageIO
import Vision

enum ImageScan {
    static func read(_ url: URL, prefersHindi: Bool) throws -> String {
        let options = [kCGImageSourceCreateThumbnailFromImageAlways: true,
                       kCGImageSourceCreateThumbnailWithTransform: true,
                       kCGImageSourceThumbnailMaxPixelSize: 3000] as [CFString: Any]
        guard let source = CGImageSourceCreateWithURL(url as CFURL, nil),
              let image = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary) else {
            throw CocoaError(.fileReadCorruptFile)
        }
        return try read(image, prefersHindi: prefersHindi)
    }

    static func read(_ image: CGImage, prefersHindi: Bool) throws -> String {
        let request = VNRecognizeTextRequest()
        request.recognitionLevel = .accurate
        let languages = try request.supportedRecognitionLanguages()
        let english = languages.first { $0.hasPrefix("en") }
        let hindi = languages.first { $0.hasPrefix("hi") }
        request.recognitionLanguages = (prefersHindi ? [hindi, english] : [english, hindi]).compactMap { $0 }
        try VNImageRequestHandler(cgImage: image).perform([request])
        return (request.results ?? []).compactMap { $0.topCandidates(1).first?.string }
            .joined(separator: "\n").trimmingCharacters(in: .whitespacesAndNewlines)
    }
}
