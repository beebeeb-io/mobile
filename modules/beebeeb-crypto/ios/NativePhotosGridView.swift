import ExpoModulesCore
import ImageIO
import Photos
import UIKit

private struct NativePhotoGridItem: PhotoGridDiffItem {
  let id: String
  let displayName: String?
  let mimeType: String?
  let monthKey: String
  let monthLabel: String
  let thumbnailUri: String?
  let localAssetId: String?
  // Flow iOS-core issue 3 — hide the image (locked file, or lock list not
  // read yet) and draw the lock glyph (known locked).
  let hideThumbnail: Bool
  let isLocked: Bool
  let placeholderColor: UIColor
  let isVideo: Bool
  let isFromBackup: Bool

  // ir-14 — the fields the old item signature compared. placeholderColor is
  // left out (it follows the position, which id order already covers).
  static func == (lhs: NativePhotoGridItem, rhs: NativePhotoGridItem) -> Bool {
    lhs.id == rhs.id
      && lhs.displayName == rhs.displayName
      && lhs.mimeType == rhs.mimeType
      && lhs.monthKey == rhs.monthKey
      && lhs.monthLabel == rhs.monthLabel
      && lhs.thumbnailUri == rhs.thumbnailUri
      && lhs.localAssetId == rhs.localAssetId
      && lhs.hideThumbnail == rhs.hideThumbnail
      && lhs.isLocked == rhs.isLocked
      && lhs.isVideo == rhs.isVideo
      && lhs.isFromBackup == rhs.isFromBackup
  }
}

private struct NativePhotoGridSection {
  let key: String
  let label: String
  var items: [NativePhotoGridItem]
}

public final class NativePhotosGridModule: Module {
  public func definition() -> ModuleDefinition {
    Name("NativePhotosGridView")

    View(NativePhotosGridView.self) {
      Events("onPhotoPress", "onSelectionChange", "onVisiblePhotoIdsChange", "onRefresh", "onZoomChange", "onPerfEvent")

      Prop("items") { (view: NativePhotosGridView, items: [[String: Any]]?) in
        view.setItems(items ?? [])
      }

      Prop("selectedIds") { (view: NativePhotosGridView, ids: [String]?) in
        view.setSelectedIds(Set(ids ?? []))
      }

      Prop("selectionMode") { (view: NativePhotosGridView, enabled: Bool?) in
        view.setSelectionMode(enabled ?? false)
      }

      Prop("refreshing") { (view: NativePhotosGridView, refreshing: Bool?) in
        view.setRefreshing(refreshing ?? false)
      }

      // 1298 — month-header colors follow the app theme (RN passes resolved
      // ink/ink3 hex). Without these the headers were hardcoded white — fine
      // over photos, near-invisible on the cream page background.
      Prop("headerTextColor") { (view: NativePhotosGridView, hex: String?) in
        view.setHeaderColors(label: UIColor(hexString: hex), count: nil)
      }

      Prop("headerCountColor") { (view: NativePhotosGridView, hex: String?) in
        view.setHeaderColors(label: nil, count: UIColor(hexString: hex))
      }

      // 1322 — the grid runs edge-to-edge under the floating chrome, so RN
      // tells it how much of the top and bottom is covered. A REAL
      // UIScrollView contentInset, not a spacer: the scrollable range grows,
      // so the first row is reachable at the top and the last at the bottom.
      // The refresh control's origin follows contentInset.top for free.
      Prop("contentInsetTop") { (view: NativePhotosGridView, value: Double?) in
        view.setContentInset(top: value.map { CGFloat($0) }, bottom: nil)
      }

      Prop("contentInsetBottom") { (view: NativePhotosGridView, value: Double?) in
        view.setContentInset(top: nil, bottom: value.map { CGFloat($0) })
      }
    }
  }
}

private final class PhotoGridLayout: UICollectionViewLayout {
  struct Transition {
    let fromColumns: Int
    let toColumns: Int
    let progress: CGFloat
  }

  var currentColumns = 4
  var itemCountsProvider: (() -> [Int])?
  private(set) var prepareCount = 0
  private(set) var attributeRequestCount = 0
  private(set) var attributeProducedCount = 0

  // 1322 — was 28, sized for a 13pt semibold label. The canvas month header is
  // SF 20/700, which needs the extra room plus breathing space above it.
  var headerHeight: CGFloat = 44
  private var transition: Transition?
  private var itemCounts: [Int] = []
  private var layoutWidth: CGFloat = 1
  private var currentSectionStarts: [CGFloat] = []
  private var transitionFromStarts: [CGFloat] = []
  private var transitionToStarts: [CGFloat] = []
  private var contentSize: CGSize = .zero

  func setTransition(from fromColumns: Int, to toColumns: Int, progress: CGFloat) {
    transition = Transition(
      fromColumns: max(1, fromColumns),
      toColumns: max(1, toColumns),
      progress: max(0, min(1, progress))
    )
  }

  func clearTransition() {
    transition = nil
  }

  override var collectionViewContentSize: CGSize {
    contentSize
  }

  override func prepare() {
    super.prepare()
    guard let collectionView else { return }
    prepareCount += 1
    layoutWidth = max(collectionView.bounds.width, 1)
    itemCounts = itemCountsProvider?() ?? []

    let finalHeight: CGFloat
    if let transition {
      transitionFromStarts = sectionStarts(itemCounts: itemCounts, columns: transition.fromColumns, width: layoutWidth)
      transitionToStarts = sectionStarts(itemCounts: itemCounts, columns: transition.toColumns, width: layoutWidth)
      currentSectionStarts = []
      finalHeight = interpolate(
        totalHeight(itemCounts: itemCounts, columns: transition.fromColumns, width: layoutWidth),
        totalHeight(itemCounts: itemCounts, columns: transition.toColumns, width: layoutWidth),
        progress: transition.progress
      )
    } else {
      currentSectionStarts = sectionStarts(itemCounts: itemCounts, columns: currentColumns, width: layoutWidth)
      transitionFromStarts = []
      transitionToStarts = []
      finalHeight = totalHeight(itemCounts: itemCounts, columns: currentColumns, width: layoutWidth)
    }

    contentSize = CGSize(width: layoutWidth, height: max(collectionView.bounds.height, finalHeight))
  }

  override func layoutAttributesForElements(in rect: CGRect) -> [UICollectionViewLayoutAttributes]? {
    attributeRequestCount += 1
    guard !itemCounts.isEmpty else { return [] }
    var attributes: [UICollectionViewLayoutAttributes] = []
    attributes.reserveCapacity(80)

    for section in itemCounts.indices {
      guard sectionIntersects(section: section, rect: rect) else { continue }
      if let header = headerAttributes(section: section), header.frame.intersects(rect) {
        attributes.append(header)
      }
      let range = visibleItemRange(section: section, rect: rect)
      guard !range.isEmpty else { continue }
      for item in range {
        let indexPath = IndexPath(item: item, section: section)
        guard let cell = cellAttributes(indexPath: indexPath), cell.frame.intersects(rect) else { continue }
        attributes.append(cell)
      }
    }
    attributeProducedCount += attributes.count
    return attributes
  }

  func metricsSnapshot() -> [String: Int] {
    [
      "prepareCount": prepareCount,
      "attributeRequestCount": attributeRequestCount,
      "attributeProducedCount": attributeProducedCount
    ]
  }

  override func layoutAttributesForItem(at indexPath: IndexPath) -> UICollectionViewLayoutAttributes? {
    cellAttributes(indexPath: indexPath)
  }

  override func layoutAttributesForSupplementaryView(
    ofKind elementKind: String,
    at indexPath: IndexPath
  ) -> UICollectionViewLayoutAttributes? {
    guard elementKind == UICollectionView.elementKindSectionHeader else { return nil }
    return headerAttributes(section: indexPath.section)
  }

  override func shouldInvalidateLayout(forBoundsChange newBounds: CGRect) -> Bool {
    guard let collectionView else { return false }
    return abs(collectionView.bounds.width - newBounds.width) > 0.5
  }

  private func sectionStarts(itemCounts: [Int], columns: Int, width: CGFloat) -> [CGFloat] {
    var starts: [CGFloat] = []
    starts.reserveCapacity(itemCounts.count)
    var y: CGFloat = 0
    for count in itemCounts {
      starts.append(y)
      y += sectionHeight(itemCount: count, columns: columns, width: width)
    }
    return starts
  }

  private func sectionHeight(itemCount: Int, columns: Int, width: CGFloat) -> CGFloat {
    let itemSide = width / CGFloat(max(columns, 1))
    let rows = ceil(CGFloat(itemCount) / CGFloat(max(columns, 1)))
    return headerHeight + rows * itemSide
  }

  private func totalHeight(itemCounts: [Int], columns: Int, width: CGFloat) -> CGFloat {
    itemCounts.reduce(CGFloat(0)) { partial, count in
      partial + sectionHeight(itemCount: count, columns: columns, width: width)
    }
  }

  private func itemFrame(
    indexPath: IndexPath,
    itemCounts: [Int],
    sectionStarts: [CGFloat],
    columns: Int,
    width: CGFloat
  ) -> CGRect {
    let safeColumns = max(columns, 1)
    let itemSide = width / CGFloat(safeColumns)
    let row = indexPath.item / safeColumns
    let column = indexPath.item % safeColumns
    let y = sectionStarts[indexPath.section] + headerHeight + CGFloat(row) * itemSide
    return CGRect(
      x: CGFloat(column) * itemSide,
      y: y,
      width: itemSide,
      height: itemSide
    ).insetBy(dx: 1, dy: 1)
  }

  private func headerAttributes(section: Int) -> UICollectionViewLayoutAttributes? {
    guard itemCounts.indices.contains(section) else { return nil }
    let indexPath = IndexPath(item: 0, section: section)
    let attributes = UICollectionViewLayoutAttributes(
      forSupplementaryViewOfKind: UICollectionView.elementKindSectionHeader,
      with: indexPath
    )
    if let transition {
      attributes.frame = interpolate(
        CGRect(x: 0, y: transitionFromStarts[section], width: layoutWidth, height: headerHeight),
        CGRect(x: 0, y: transitionToStarts[section], width: layoutWidth, height: headerHeight),
        progress: transition.progress
      )
    } else {
      attributes.frame = CGRect(x: 0, y: currentSectionStarts[section], width: layoutWidth, height: headerHeight)
    }
    attributes.zIndex = 1
    return attributes
  }

  private func cellAttributes(indexPath: IndexPath) -> UICollectionViewLayoutAttributes? {
    guard itemCounts.indices.contains(indexPath.section),
          indexPath.item >= 0,
          indexPath.item < itemCounts[indexPath.section] else { return nil }
    let attributes = UICollectionViewLayoutAttributes(forCellWith: indexPath)
    if let transition {
      attributes.frame = interpolate(
        itemFrame(
          indexPath: indexPath,
          itemCounts: itemCounts,
          sectionStarts: transitionFromStarts,
          columns: transition.fromColumns,
          width: layoutWidth
        ),
        itemFrame(
          indexPath: indexPath,
          itemCounts: itemCounts,
          sectionStarts: transitionToStarts,
          columns: transition.toColumns,
          width: layoutWidth
        ),
        progress: transition.progress
      )
    } else {
      attributes.frame = itemFrame(
        indexPath: indexPath,
        itemCounts: itemCounts,
        sectionStarts: currentSectionStarts,
        columns: currentColumns,
        width: layoutWidth
      )
    }
    return attributes
  }

  private func visibleItemRange(section: Int, rect: CGRect) -> Range<Int> {
    guard itemCounts.indices.contains(section), itemCounts[section] > 0 else { return 0..<0 }
    if let transition {
      let first = roughVisibleItemRange(
        section: section,
        rect: rect,
        sectionStarts: transitionFromStarts,
        columns: transition.fromColumns
      )
      let second = roughVisibleItemRange(
        section: section,
        rect: rect,
        sectionStarts: transitionToStarts,
        columns: transition.toColumns
      )
      guard !first.isEmpty || !second.isEmpty else { return 0..<0 }
      return min(first.lowerBound, second.lowerBound)..<max(first.upperBound, second.upperBound)
    }
    return roughVisibleItemRange(section: section, rect: rect, sectionStarts: currentSectionStarts, columns: currentColumns)
  }

  private func roughVisibleItemRange(
    section: Int,
    rect: CGRect,
    sectionStarts: [CGFloat],
    columns: Int
  ) -> Range<Int> {
    guard sectionStarts.indices.contains(section), itemCounts.indices.contains(section) else { return 0..<0 }
    let count = itemCounts[section]
    let safeColumns = max(columns, 1)
    let itemSide = layoutWidth / CGFloat(safeColumns)
    let rowCount = Int(ceil(CGFloat(count) / CGFloat(safeColumns)))
    let itemTop = sectionStarts[section] + headerHeight
    let itemBottom = itemTop + CGFloat(rowCount) * itemSide
    guard rect.maxY >= itemTop, rect.minY <= itemBottom else { return 0..<0 }
    let firstRow = max(0, Int(floor((rect.minY - sectionStarts[section] - headerHeight) / itemSide)) - 2)
    let lastRow = min(rowCount - 1, max(0, Int(ceil((rect.maxY - sectionStarts[section] - headerHeight) / itemSide)) + 2))
    let lower = min(count, max(0, firstRow * safeColumns))
    let upper = min(count, max(lower, (lastRow + 1) * safeColumns))
    return lower..<upper
  }

  private func sectionIntersects(section: Int, rect: CGRect) -> Bool {
    if let transition {
      return sectionFrame(section: section, starts: transitionFromStarts, columns: transition.fromColumns).intersects(rect)
        || sectionFrame(section: section, starts: transitionToStarts, columns: transition.toColumns).intersects(rect)
    }
    return sectionFrame(section: section, starts: currentSectionStarts, columns: currentColumns).intersects(rect)
  }

  private func sectionFrame(section: Int, starts: [CGFloat], columns: Int) -> CGRect {
    guard starts.indices.contains(section), itemCounts.indices.contains(section) else { return .null }
    return CGRect(
      x: 0,
      y: starts[section],
      width: layoutWidth,
      height: sectionHeight(itemCount: itemCounts[section], columns: columns, width: layoutWidth)
    )
  }

  private func interpolate(_ start: CGRect, _ end: CGRect, progress: CGFloat) -> CGRect {
    CGRect(
      x: interpolate(start.minX, end.minX, progress: progress),
      y: interpolate(start.minY, end.minY, progress: progress),
      width: interpolate(start.width, end.width, progress: progress),
      height: interpolate(start.height, end.height, progress: progress)
    )
  }

  private func interpolate(_ start: CGFloat, _ end: CGFloat, progress: CGFloat) -> CGFloat {
    start + (end - start) * progress
  }
}

public final class NativePhotosGridView: ExpoView {
  let onPhotoPress = EventDispatcher()
  let onSelectionChange = EventDispatcher()
  let onVisiblePhotoIdsChange = EventDispatcher()
  let onRefresh = EventDispatcher()
  let onZoomChange = EventDispatcher()
  let onPerfEvent = EventDispatcher()

  private enum ElementKind {
    static let header = "beebeeb.photo-grid.header"
  }

  private let columns: [Int] = [2, 4, 7, 12]

  static func thumbnailVariant(forColumns columns: Int) -> String {
    ThumbnailVariantPolicy.variant(forColumns: columns)
  }
  private var currentColumns = 4
  private var pinchStartColumns = 4
  private var pinchTargetColumns = 4
  private var selectionMode = false
  private var selectedIds = Set<String>()
  private var sections: [NativePhotoGridSection] = []
  fileprivate var headerLabelColor: UIColor?
  fileprivate var headerCountColor: UIColor?

  func setHeaderColors(label: UIColor?, count: UIColor?) {
    if let label { headerLabelColor = label }
    if let count { headerCountColor = count }
    // Headers are reusable supplementary views — repaint the visible ones.
    for header in collectionView.visibleSupplementaryViews(ofKind: UICollectionView.elementKindSectionHeader) {
      (header as? PhotoGridHeaderView)?.applyColors(label: headerLabelColor, count: headerCountColor)
    }
  }
  /// 1322 — how much of the grid is covered by the floating chrome.
  /// Applied as a real `UIScrollView.contentInset`, so the scrollable range
  /// grows by the same amount: the first row can be scrolled clear of the
  /// header and the last row clear of the tab bar. A spacer would look the
  /// same at rest and be unreachable at the ends.
  func setContentInset(top: CGFloat?, bottom: CGFloat?) {
    var inset = collectionView.contentInset
    if let top { inset.top = top }
    if let bottom { inset.bottom = bottom }
    guard inset != collectionView.contentInset else { return }

    // Preserve the visual scroll position across an inset change, otherwise
    // the content jumps by the delta whenever the header resizes.
    let wasAtTop = collectionView.contentOffset.y <= -collectionView.contentInset.top + 0.5
    let topDelta = inset.top - collectionView.contentInset.top
    collectionView.contentInset = inset
    collectionView.verticalScrollIndicatorInsets = inset
    if wasAtTop {
      collectionView.setContentOffset(CGPoint(x: 0, y: -inset.top), animated: false)
    } else if topDelta != 0 {
      collectionView.setContentOffset(
        CGPoint(x: collectionView.contentOffset.x, y: collectionView.contentOffset.y - topDelta),
        animated: false
      )
    }
  }

  private var indexPathById: [String: IndexPath] = [:]
  // ir-14 — the applied items in prop order; setItems compares against
  // these instead of building signature strings.
  private var currentItems: [NativePhotoGridItem] = []
  private var visibleIds = Set<String>()
  private var imageRequests: [String: PHImageRequestID] = [:]
  private let photoCachingManager = PHCachingImageManager()
  private var preheatedLocalAssetIds = Set<String>()
  private weak var selectionDragRecognizer: UIPanGestureRecognizer?
  private var visibleDispatchWorkItem: DispatchWorkItem?
  private var preheatWorkItem: DispatchWorkItem?
  private var selectionDispatchWorkItem: DispatchWorkItem?
  private var isScrollingWithMomentum = false
  private var needsVisibleReconfigureAfterScroll = false
  private var needsScrollSideEffectsAfterScroll = false
  private var pendingItemsAfterScroll: [NativePhotoGridItem]?
  private var thumbnailPrefetchTasks: [String: Task<Void, Never>] = [:]
  private var isPinchingGrid = false
  private var isDragSelecting = false
  private var isSelectionLongPressActive = false
  private var autoscrollLink: CADisplayLink?
  private var autoscrollVelocity: CGFloat = 0
  private var lastViewportDragPoint: CGPoint?
  private var lastSelectionDragIndexPath: IndexPath?
  private var lastAutoscrollTimestamp: CFTimeInterval = 0
  private var pinchAnchor: CGPoint = .zero
  private var pinchChangedCount = 0
  private var pinchSkippedCount = 0
  private var pinchAppliedFrameCount = 0
  private var pinchLayoutTotalMs: Double = 0
  private var pinchLayoutMaxMs: Double = 0
  private var pinchLayoutMetricsStart: [String: Int] = [:]
  private var pinchThumbnailMetricsStart = PhotoGridCell.Metrics()

  private lazy var gridLayout: PhotoGridLayout = {
    let layout = PhotoGridLayout()
    layout.currentColumns = currentColumns
    layout.headerHeight = PhotoGridHeaderView.preferredHeight(compatibleWith: traitCollection)
    layout.itemCountsProvider = { [weak self] in
      self?.sections.map(\.items.count) ?? []
    }
    return layout
  }()

  private lazy var collectionView: UICollectionView = {
    let view = UICollectionView(frame: .zero, collectionViewLayout: gridLayout)
    view.backgroundColor = .clear
    view.clipsToBounds = true
    // 1322 — RN owns the inset. Left on .automatic, UIKit would add its own
    // safe-area inset on top of the one we set and the grid would start
    // roughly twice too far down.
    view.contentInsetAdjustmentBehavior = .never
    view.alwaysBounceVertical = true
    view.decelerationRate = .normal
    view.delaysContentTouches = false
    view.allowsMultipleSelection = true
    view.dataSource = self
    view.prefetchDataSource = self
    view.delegate = self
    view.register(PhotoGridCell.self, forCellWithReuseIdentifier: PhotoGridCell.reuseIdentifier)
    view.register(
      PhotoGridHeaderView.self,
      forSupplementaryViewOfKind: UICollectionView.elementKindSectionHeader,
      withReuseIdentifier: PhotoGridHeaderView.reuseIdentifier
    )
    let refresh = UIRefreshControl()
    refresh.addTarget(self, action: #selector(handleRefresh), for: .valueChanged)
    view.refreshControl = refresh
    return view
  }()

  private var isCollectionViewScrolling: Bool {
    collectionView.isTracking || collectionView.isDragging || collectionView.isDecelerating || isScrollingWithMomentum
  }

  required init(appContext: AppContext? = nil) {
    super.init(appContext: appContext)
    clipsToBounds = true
    addSubview(collectionView)

    let pinch = UIPinchGestureRecognizer(target: self, action: #selector(handlePinch(_:)))
    collectionView.addGestureRecognizer(pinch)

    let longPress = UILongPressGestureRecognizer(target: self, action: #selector(handleLongPress(_:)))
    longPress.minimumPressDuration = 0.24
    collectionView.addGestureRecognizer(longPress)

    let drag = UIPanGestureRecognizer(target: self, action: #selector(handleSelectionDrag(_:)))
    drag.minimumNumberOfTouches = 1
    drag.maximumNumberOfTouches = 1
    drag.delegate = self
    drag.cancelsTouchesInView = false
    selectionDragRecognizer = drag
    collectionView.addGestureRecognizer(drag)
    collectionView.panGestureRecognizer.require(toFail: drag)
  }

  deinit {
    visibleDispatchWorkItem?.cancel()
    preheatWorkItem?.cancel()
    selectionDispatchWorkItem?.cancel()
    thumbnailPrefetchTasks.values.forEach { $0.cancel() }
    autoscrollLink?.invalidate()
  }

  public override func layoutSubviews() {
    super.layoutSubviews()
    collectionView.frame = bounds
  }

  public override func traitCollectionDidChange(_ previousTraitCollection: UITraitCollection?) {
    super.traitCollectionDidChange(previousTraitCollection)
    guard previousTraitCollection?.preferredContentSizeCategory != traitCollection.preferredContentSizeCategory else {
      return
    }

    gridLayout.headerHeight = PhotoGridHeaderView.preferredHeight(compatibleWith: traitCollection)
    gridLayout.invalidateLayout()
    for header in collectionView.visibleSupplementaryViews(ofKind: UICollectionView.elementKindSectionHeader) {
      header.setNeedsLayout()
    }
  }

  func setItems(_ rawItems: [[String: Any]]) {
    // ir-14 — an unchanged payload returns here without building a new
    // array or any signature string.
    // The compare parse skips the UIColor (== ignores it).
    if PhotoGridItemsDiff.rawMatches(rawItems, stored: currentItems, parse: Self.parseItemForCompare) {
      // A payload queued during a scroll is stale once the prop is back to
      // what the grid shows.
      pendingItemsAfterScroll = nil
      return
    }
    let nextItems = rawItems.compactMap { Self.parseItem($0) }
    if PhotoGridItemsDiff.sameItems(nextItems, currentItems) {
      pendingItemsAfterScroll = nil
      return
    }

    if isCollectionViewScrolling, !PhotoGridItemsDiff.sameLayout(nextItems, currentItems) {
      pendingItemsAfterScroll = nextItems
      needsScrollSideEffectsAfterScroll = true
      return
    }

    applyItems(nextItems)
  }

  private func applyItems(_ nextItems: [NativePhotoGridItem]) {
    pendingItemsAfterScroll = nil
    let previousSelectedIds = selectedIds
    let previousSelectionMode = selectionMode
    var grouped: [NativePhotoGridSection] = []
    var sectionIndex: [String: Int] = [:]

    for item in nextItems {
      if let index = sectionIndex[item.monthKey] {
        grouped[index].items.append(item)
      } else {
        sectionIndex[item.monthKey] = grouped.count
        grouped.append(NativePhotoGridSection(key: item.monthKey, label: item.monthLabel, items: [item]))
      }
    }

    sections = grouped
    var nextIndexPathById: [String: IndexPath] = [:]
    for sectionIndex in grouped.indices {
      for itemIndex in grouped[sectionIndex].items.indices {
        nextIndexPathById[grouped[sectionIndex].items[itemIndex].id] = IndexPath(item: itemIndex, section: sectionIndex)
      }
    }
    indexPathById = nextIndexPathById
    selectedIds = selectedIds.intersection(Set(nextItems.map(\.id)))
    if selectedIds.isEmpty {
      selectionMode = false
      setDragSelectionActive(false)
    }
    let layoutChanged = !PhotoGridItemsDiff.sameLayout(nextItems, currentItems)
    currentItems = nextItems
    if !layoutChanged {
      if isCollectionViewScrolling {
        needsVisibleReconfigureAfterScroll = true
      } else {
        reconfigureVisibleCells()
      }
    } else {
      collectionView.reloadData()
      DispatchQueue.main.async { [weak self] in
        guard let self else { return }
        self.collectionView.layoutIfNeeded()
        self.dispatchVisibleIds()
        self.updatePhotoKitPreheat()
      }
    }
    if layoutChanged || selectedIds != previousSelectedIds || selectionMode != previousSelectionMode {
      applySelectedState()
    }
    if isCollectionViewScrolling {
      needsScrollSideEffectsAfterScroll = true
    } else {
      dispatchVisibleIds()
      updatePhotoKitPreheat()
    }
    if selectedIds != previousSelectedIds || selectionMode != previousSelectionMode {
      dispatchSelectionChange()
    }
  }

  func setSelectedIds(_ ids: Set<String>) {
    let nextSelectionMode = !ids.isEmpty
    guard ids != selectedIds || nextSelectionMode != selectionMode else { return }
    selectedIds = ids
    selectionMode = nextSelectionMode
    if !nextSelectionMode {
      setDragSelectionActive(false)
    }
    applySelectedState()
  }

  func setSelectionMode(_ enabled: Bool) {
    guard enabled != selectionMode || (!enabled && !selectedIds.isEmpty) else { return }
    selectionMode = enabled
    if !enabled {
      selectedIds.removeAll()
      setDragSelectionActive(false)
    }
    applySelectedState()
  }

  func setRefreshing(_ refreshing: Bool) {
    if refreshing {
      if collectionView.refreshControl?.isRefreshing == false {
        collectionView.refreshControl?.beginRefreshing()
      }
    } else {
      collectionView.refreshControl?.endRefreshing()
    }
  }

  @objc private func handleRefresh() {
    onRefresh()
  }

  @objc private func handlePinch(_ recognizer: UIPinchGestureRecognizer) {
    switch recognizer.state {
    case .began:
      pinchStartColumns = currentColumns
      pinchTargetColumns = currentColumns
      resetPinchMetrics()
      pinchAnchor = recognizer.location(in: self)
      isPinchingGrid = true
      visibleDispatchWorkItem?.cancel()
      visibleDispatchWorkItem = nil
      preheatWorkItem?.cancel()
      preheatWorkItem = nil
      collectionView.layer.zPosition = 10
    case .changed:
      pinchChangedCount += 1
      pinchTargetColumns = columnsFor(scale: recognizer.scale, start: pinchStartColumns)
    case .ended:
      let next = columnsFor(scale: recognizer.scale, start: pinchStartColumns)
      let anchor = recognizer.location(in: self)
      finishPinch(columns: next, anchor: anchor)
    case .cancelled, .failed:
      cancelPinch()
    default:
      break
    }
  }

  @objc private func handleLongPress(_ recognizer: UILongPressGestureRecognizer) {
    switch recognizer.state {
    case .began:
      let point = recognizer.location(in: collectionView)
      guard let indexPath = collectionView.indexPathForItem(at: point),
            let item = item(at: indexPath) else { return }
      isSelectionLongPressActive = true
      selectionMode = true
      selectedIds = [item.id]
      lastSelectionDragIndexPath = indexPath
      applySelectedState()
      dispatchSelectionChange()
    case .ended, .cancelled, .failed:
      isSelectionLongPressActive = false
      if !isDragSelecting {
        setDragSelectionActive(false)
      }
    default:
      break
    }
  }

  @objc private func handleSelectionDrag(_ recognizer: UIPanGestureRecognizer) {
    guard selectionMode else {
      setDragSelectionActive(false)
      return
    }
    let contentPoint = recognizer.location(in: collectionView)
    let viewportPoint = recognizer.location(in: self)
    lastViewportDragPoint = viewportPoint

    switch recognizer.state {
    case .began:
      setDragSelectionActive(true)
      beginDragPath(to: contentPoint)
      updateAutoscroll(viewportPoint: viewportPoint)
    case .changed:
      selectDragPath(to: contentPoint)
      updateAutoscroll(viewportPoint: viewportPoint)
    default:
      setDragSelectionActive(false)
      dispatchSelectionChange()
    }
  }

  private func beginDragPath(to point: CGPoint) {
    guard let indexPath = selectableIndexPath(at: point) else {
      if !isSelectionLongPressActive {
        lastSelectionDragIndexPath = nil
      }
      return
    }
    let anchor = PhotoGridDragSelectionPolicy.anchor(
      forNewDragAt: indexPath,
      pendingLongPressAnchor: lastSelectionDragIndexPath,
      longPressIsActive: isSelectionLongPressActive
    )
    if anchor == indexPath {
      selectItem(at: indexPath)
    } else {
      selectContiguousRange(from: anchor, to: indexPath)
    }
    lastSelectionDragIndexPath = indexPath
  }

  private func selectDragPath(to point: CGPoint) {
    guard let indexPath = selectableIndexPath(at: point) else { return }
    if let previous = lastSelectionDragIndexPath {
      selectContiguousRange(from: previous, to: indexPath)
    } else {
      selectItem(at: indexPath)
    }
    lastSelectionDragIndexPath = indexPath
  }

  @discardableResult
  private func selectItem(at indexPath: IndexPath) -> Bool {
    guard let item = item(at: indexPath),
          !selectedIds.contains(item.id) else { return false }
    selectedIds.insert(item.id)
    collectionView.selectItem(at: indexPath, animated: false, scrollPosition: [])
    if let cell = collectionView.cellForItem(at: indexPath) as? PhotoGridCell {
      cell.setSelectionMode(true, selected: true)
    }
    return true
  }

  private func selectContiguousRange(from start: IndexPath, to end: IndexPath) {
    guard let startIndex = flatItemIndex(for: start),
          let endIndex = flatItemIndex(for: end) else {
      if selectItem(at: end) {
        scheduleSelectionChange()
      }
      return
    }

    let itemCount = sections.reduce(0) { $0 + $1.items.count }
    guard let selectedRange = PhotoGridDragSelectionPolicy.selectedRange(
      from: startIndex,
      to: endIndex,
      itemCount: itemCount
    ) else { return }

    var changed = false
    for flatIndex in selectedRange {
      guard let indexPath = indexPath(forFlatItemIndex: flatIndex) else { continue }
      changed = selectItem(at: indexPath) || changed
    }
    if changed {
      scheduleSelectionChange()
    }
  }

  private func selectableIndexPath(at point: CGPoint) -> IndexPath? {
    guard !collectionView.bounds.isEmpty, collectionView.contentSize.height > 0 else { return nil }

    let minX = collectionView.bounds.minX + 1
    let maxX = collectionView.bounds.maxX - 1
    let minY = -collectionView.adjustedContentInset.top + 1
    let maxY = max(minY, collectionView.contentSize.height + collectionView.adjustedContentInset.bottom - 1)
    let clampedPoint = CGPoint(
      x: min(maxX, max(minX, point.x)),
      y: min(maxY, max(minY, point.y))
    )

    if let indexPath = collectionView.indexPathForItem(at: clampedPoint) {
      return indexPath
    }

    let rowProbe = CGRect(
      x: collectionView.bounds.minX,
      y: clampedPoint.y - 8,
      width: collectionView.bounds.width,
      height: 16
    )
    let attributes = (collectionView.collectionViewLayout.layoutAttributesForElements(in: rowProbe) ?? [])
      .filter { $0.representedElementCategory == .cell }
    return attributes.min { lhs, rhs in
      abs(lhs.center.x - clampedPoint.x) < abs(rhs.center.x - clampedPoint.x)
    }?.indexPath
  }

  private func flatItemIndex(for indexPath: IndexPath) -> Int? {
    guard sections.indices.contains(indexPath.section),
          sections[indexPath.section].items.indices.contains(indexPath.item) else {
      return nil
    }
    return sections[..<indexPath.section].reduce(0) { $0 + $1.items.count } + indexPath.item
  }

  private func indexPath(forFlatItemIndex flatIndex: Int) -> IndexPath? {
    guard flatIndex >= 0 else { return nil }
    var offset = flatIndex
    for sectionIndex in sections.indices {
      let itemCount = sections[sectionIndex].items.count
      if offset < itemCount {
        return IndexPath(item: offset, section: sectionIndex)
      }
      offset -= itemCount
    }
    return nil
  }

  private func updateAutoscroll(viewportPoint: CGPoint) {
    let minY = collectionView.frame.minY + collectionView.adjustedContentInset.top
    let maxY = collectionView.frame.maxY - collectionView.adjustedContentInset.bottom
    autoscrollVelocity = PhotoGridDragSelectionPolicy.autoscrollVelocity(
      pointerY: viewportPoint.y,
      visibleMinY: minY,
      visibleMaxY: maxY
    )

    if abs(autoscrollVelocity) > 1 {
      if autoscrollLink == nil {
        autoscrollLink = CADisplayLink(target: self, selector: #selector(handleAutoscroll(_:)))
        lastAutoscrollTimestamp = 0
        autoscrollLink?.add(to: .main, forMode: .common)
      }
    } else {
      stopAutoscroll()
    }
  }

  @objc private func handleAutoscroll(_ link: CADisplayLink) {
    guard abs(autoscrollVelocity) > 1 else {
      stopAutoscroll()
      return
    }
    let elapsed: CGFloat
    if lastAutoscrollTimestamp > 0 {
      elapsed = CGFloat(min(1.0 / 30.0, max(1.0 / 120.0, link.timestamp - lastAutoscrollTimestamp)))
    } else {
      elapsed = CGFloat(link.duration)
    }
    lastAutoscrollTimestamp = link.timestamp

    let minY = -collectionView.adjustedContentInset.top
    let maxY = max(minY, collectionView.contentSize.height - collectionView.bounds.height + collectionView.adjustedContentInset.bottom)
    let nextY = min(maxY, max(minY, collectionView.contentOffset.y + autoscrollVelocity * elapsed))
    guard nextY != collectionView.contentOffset.y else {
      stopAutoscroll()
      return
    }

    collectionView.setContentOffset(CGPoint(x: collectionView.contentOffset.x, y: nextY), animated: false)
    if let viewportPoint = lastViewportDragPoint {
      let contentPoint = collectionView.convert(viewportPoint, from: self)
      selectDragPath(to: contentPoint)
    }
    scheduleVisibleIdsDispatch()
    schedulePhotoKitPreheat()
  }

  private func stopAutoscroll() {
    autoscrollLink?.invalidate()
    autoscrollLink = nil
    autoscrollVelocity = 0
    lastAutoscrollTimestamp = 0
  }

  private func setDragSelectionActive(_ active: Bool) {
    isDragSelecting = active
    collectionView.isScrollEnabled = PhotoGridDragSelectionPolicy.isUserScrollingEnabled(
      isDragSelecting: isDragSelecting
    )
    if !active {
      stopAutoscroll()
      lastViewportDragPoint = nil
      lastSelectionDragIndexPath = nil
    }
  }

  private func resetPinchMetrics() {
    pinchChangedCount = 0
    pinchSkippedCount = 0
    pinchAppliedFrameCount = 0
    pinchLayoutTotalMs = 0
    pinchLayoutMaxMs = 0
    pinchLayoutMetricsStart = gridLayout.metricsSnapshot()
    pinchThumbnailMetricsStart = PhotoGridCell.metricsSnapshot()
  }

  private func finishPinch(columns: Int, anchor: CGPoint) {
    collectionView.layer.zPosition = 0
    isPinchingGrid = false
    if columns != currentColumns {
      let started = CACurrentMediaTime()
      UIView.transition(with: collectionView, duration: 0.18,
        options: [.transitionCrossDissolve, .allowUserInteraction], animations: {
          self.relayout(columns: columns, anchor: anchor, animated: false)
        })
      let elapsedMs = (CACurrentMediaTime() - started) * 1000
      pinchAppliedFrameCount = 1
      pinchLayoutTotalMs = elapsedMs
      pinchLayoutMaxMs = elapsedMs
    } else {
      dispatchVisibleIds()
      updatePhotoKitPreheat()
    }
    emitPinchPerfEvent(result: "ended", columns: columns)
  }

  private func cancelPinch() {
    collectionView.layer.zPosition = 0
    isPinchingGrid = false
    dispatchVisibleIds()
    updatePhotoKitPreheat()
    emitPinchPerfEvent(result: "cancelled", columns: currentColumns)
  }

  private func emitPinchPerfEvent(result: String, columns: Int) {
    let layoutMetrics = gridLayout.metricsSnapshot()
    let thumbnailMetrics = PhotoGridCell.metricsSnapshot()
    let thumbnailDelta = thumbnailMetrics.delta(from: pinchThumbnailMetricsStart)
    let frames = max(pinchAppliedFrameCount, 1)
    let payload: [String: Any] = [
      "type": "pinch",
      "result": result,
      "columns": columns,
      "changes": pinchChangedCount,
      "skipped": pinchSkippedCount,
      "frames": pinchAppliedFrameCount,
      "layoutAvgMs": pinchLayoutTotalMs / Double(frames),
      "layoutMaxMs": pinchLayoutMaxMs,
      "layoutPrepares": layoutMetrics["prepareCount", default: 0] - pinchLayoutMetricsStart["prepareCount", default: 0],
      "attributeRequests": layoutMetrics["attributeRequestCount", default: 0] - pinchLayoutMetricsStart["attributeRequestCount", default: 0],
      "attributeProduced": layoutMetrics["attributeProducedCount", default: 0] - pinchLayoutMetricsStart["attributeProducedCount", default: 0],
      "sourceCacheHits": thumbnailDelta.sourceCacheHits,
      "fileCacheHits": thumbnailDelta.fileCacheHits,
      "fileLoadStarts": thumbnailDelta.fileLoadStarts,
      "localAssetStarts": thumbnailDelta.localAssetStarts
    ]
    RuntimeTrace.event("photos.native.pinch.perf", payload)
    onPerfEvent(payload)
  }

  private func relayout(columns: Int, anchor: CGPoint, animated: Bool = false) {
    let oldContentHeight = max(collectionView.contentSize.height, 1)
    let anchorAbsoluteY = collectionView.contentOffset.y + anchor.y
    let anchorRatio = anchorAbsoluteY / oldContentHeight
    currentColumns = columns
    gridLayout.currentColumns = columns
    gridLayout.clearTransition()
    let updates = {
      self.gridLayout.invalidateLayout()
      self.collectionView.layoutIfNeeded()
      self.keepAnchor(anchor, atContentRatio: anchorRatio)
    }
    if animated {
      UIView.animate(withDuration: 0.22, delay: 0, options: [.curveEaseOut, .allowUserInteraction], animations: updates)
    } else {
      updates()
    }
    onZoomChange(["columns": currentColumns])
    reconfigureVisibleCells()
    dispatchVisibleIds()
    updatePhotoKitPreheat()
  }

  private func columnsFor(scale: CGFloat, start: Int) -> Int {
    guard let startIndex = columns.firstIndex(of: start) else { return start }
    var nextIndex = startIndex
    if scale < 0.48 {
      nextIndex += 3
    } else if scale < 0.68 {
      nextIndex += 2
    } else if scale < 0.9 {
      nextIndex += 1
    } else if scale > 2.1 {
      nextIndex -= 3
    } else if scale > 1.55 {
      nextIndex -= 2
    } else if scale > 1.12 {
      nextIndex -= 1
    }
    return columns[min(columns.count - 1, max(0, nextIndex))]
  }

  private func keepAnchor(_ anchor: CGPoint, atContentRatio anchorRatio: CGFloat) {
    let newContentHeight = max(collectionView.contentSize.height, 1)
    let nextY = (newContentHeight * anchorRatio) - anchor.y
    let minY = -collectionView.adjustedContentInset.top
    let maxY = max(minY, collectionView.contentSize.height - collectionView.bounds.height + collectionView.adjustedContentInset.bottom)
    collectionView.contentOffset.y = min(maxY, max(minY, nextY))
  }

  private func item(at indexPath: IndexPath) -> NativePhotoGridItem? {
    guard sections.indices.contains(indexPath.section),
          sections[indexPath.section].items.indices.contains(indexPath.item) else {
      return nil
    }
    return sections[indexPath.section].items[indexPath.item]
  }

  private func reconfigureVisibleCells() {
    for cell in collectionView.visibleCells {
      guard let photoCell = cell as? PhotoGridCell,
            let indexPath = collectionView.indexPath(for: cell),
            let item = item(at: indexPath) else { continue }
      photoCell.configure(item: item, columns: currentColumns, imageManager: photoCachingManager)
      photoCell.setSelectionMode(selectionMode, selected: selectedIds.contains(item.id))
    }
  }

  private func applySelectedState() {
    collectionView.allowsMultipleSelection = true
    let wantedIndexPaths = Set(selectedIds.compactMap { indexPathById[$0] })
    let currentIndexPaths = Set(collectionView.indexPathsForSelectedItems ?? [])
    for indexPath in currentIndexPaths.subtracting(wantedIndexPaths) {
      collectionView.deselectItem(at: indexPath, animated: false)
    }
    for indexPath in wantedIndexPaths.subtracting(currentIndexPaths) {
      collectionView.selectItem(at: indexPath, animated: false, scrollPosition: [])
    }
    collectionView.visibleCells.compactMap { $0 as? PhotoGridCell }.forEach { cell in
      guard let indexPath = collectionView.indexPath(for: cell),
            let item = item(at: indexPath) else { return }
      cell.setSelectionMode(selectionMode, selected: selectedIds.contains(item.id))
    }
  }

  private func dispatchSelectionChange() {
    selectionDispatchWorkItem?.cancel()
    selectionDispatchWorkItem = nil
    onSelectionChange([
      "selectedIds": Array(selectedIds).sorted(),
      "selectionMode": selectionMode && !selectedIds.isEmpty
    ])
  }

  private func scheduleSelectionChange() {
    guard selectionDispatchWorkItem == nil else { return }
    let workItem = DispatchWorkItem { [weak self] in
      guard let self else { return }
      self.selectionDispatchWorkItem = nil
      self.dispatchSelectionChange()
    }
    selectionDispatchWorkItem = workItem
    DispatchQueue.main.asyncAfter(deadline: .now() + 0.06, execute: workItem)
  }

  private func dispatchVisibleIds() {
    let next = Set(collectionView.indexPathsForVisibleItems.compactMap { item(at: $0)?.id })
    guard next != visibleIds else { return }
    visibleIds = next
    onVisiblePhotoIdsChange(["ids": Array(next).sorted()])
  }

  private func scheduleVisibleIdsDispatch() {
    guard visibleDispatchWorkItem == nil else { return }
    let workItem = DispatchWorkItem { [weak self] in
      guard let self else { return }
      self.visibleDispatchWorkItem = nil
      self.dispatchVisibleIds()
    }
    visibleDispatchWorkItem = workItem
    DispatchQueue.main.asyncAfter(deadline: .now() + 0.16, execute: workItem)
  }

  private func updatePhotoKitPreheat() {
    guard !collectionView.bounds.isEmpty else { return }
    let preheatRect = collectionView.bounds.insetBy(dx: 0, dy: -collectionView.bounds.height * 1.5)
    let attributes = collectionView.collectionViewLayout.layoutAttributesForElements(in: preheatRect) ?? []
    let nextIds = Set(attributes.compactMap { item(at: $0.indexPath)?.localAssetId })
    guard nextIds != preheatedLocalAssetIds else { return }

    let targetSize = CGSize(
      width: max(collectionView.bounds.width / CGFloat(max(currentColumns, 1)), 160) * UIScreen.main.scale,
      height: max(collectionView.bounds.width / CGFloat(max(currentColumns, 1)), 160) * UIScreen.main.scale
    )
    let startIds = Array(nextIds.subtracting(preheatedLocalAssetIds))
    let stopIds = Array(preheatedLocalAssetIds.subtracting(nextIds))
    if !startIds.isEmpty {
      let assets = PHAsset.fetchAssets(withLocalIdentifiers: startIds, options: nil)
      photoCachingManager.startCachingImages(for: assets.objects(), targetSize: targetSize, contentMode: .aspectFill, options: nil)
    }
    if !stopIds.isEmpty {
      let assets = PHAsset.fetchAssets(withLocalIdentifiers: stopIds, options: nil)
      photoCachingManager.stopCachingImages(for: assets.objects(), targetSize: targetSize, contentMode: .aspectFill, options: nil)
    }
    preheatedLocalAssetIds = nextIds
  }

  private func schedulePhotoKitPreheat() {
    guard preheatWorkItem == nil else { return }
    let workItem = DispatchWorkItem { [weak self] in
      guard let self else { return }
      self.preheatWorkItem = nil
      self.updatePhotoKitPreheat()
    }
    preheatWorkItem = workItem
    DispatchQueue.main.asyncAfter(deadline: .now() + 0.24, execute: workItem)
  }

  private func flushScrollSideEffects() {
    RuntimeTrace.event("photos.native.flush_scroll_side_effects", [
      "hasPendingItems": pendingItemsAfterScroll != nil,
      "needsVisibleReconfigure": needsVisibleReconfigureAfterScroll,
      "needsScrollSideEffects": needsScrollSideEffectsAfterScroll
    ])
    isScrollingWithMomentum = false
    visibleDispatchWorkItem?.cancel()
    visibleDispatchWorkItem = nil
    preheatWorkItem?.cancel()
    preheatWorkItem = nil
    if let pendingItemsAfterScroll {
      self.pendingItemsAfterScroll = nil
      needsVisibleReconfigureAfterScroll = false
      needsScrollSideEffectsAfterScroll = false
      applyItems(pendingItemsAfterScroll)
      return
    }
    if needsVisibleReconfigureAfterScroll {
      needsVisibleReconfigureAfterScroll = false
      reconfigureVisibleCells()
    }
    needsScrollSideEffectsAfterScroll = false
    dispatchVisibleIds()
    updatePhotoKitPreheat()
  }

  private static let comparePlaceholderColor = UIColor(white: 0.82, alpha: 1)

  private static func parseItemForCompare(_ raw: [String: Any]) -> NativePhotoGridItem? {
    parseItem(raw, resolveColor: false)
  }

  private static func parseItem(_ raw: [String: Any], resolveColor: Bool = true) -> NativePhotoGridItem? {
    guard let id = raw["id"] as? String,
          let monthKey = raw["monthKey"] as? String,
          let monthLabel = raw["monthLabel"] as? String else {
      return nil
    }
    return NativePhotoGridItem(
      id: id,
      displayName: raw["displayName"] as? String,
      mimeType: raw["mimeType"] as? String,
      monthKey: monthKey,
      monthLabel: monthLabel,
      thumbnailUri: raw["thumbnailUri"] as? String,
      localAssetId: raw["localAssetId"] as? String,
      hideThumbnail: raw["hideThumbnail"] as? Bool ?? false,
      isLocked: raw["isLocked"] as? Bool ?? false,
      placeholderColor: resolveColor
        ? (UIColor(hexString: raw["placeholderColor"] as? String) ?? UIColor(white: 0.82, alpha: 1))
        : comparePlaceholderColor,
      isVideo: raw["isVideo"] as? Bool ?? false,
      isFromBackup: raw["isFromBackup"] as? Bool ?? false
    )
  }
}

extension NativePhotosGridView: UICollectionViewDataSource, UICollectionViewDelegate {
  public func numberOfSections(in collectionView: UICollectionView) -> Int {
    sections.count
  }

  public func collectionView(_ collectionView: UICollectionView, numberOfItemsInSection section: Int) -> Int {
    sections[section].items.count
  }

  public func collectionView(_ collectionView: UICollectionView, cellForItemAt indexPath: IndexPath) -> UICollectionViewCell {
    let cell = collectionView.dequeueReusableCell(withReuseIdentifier: PhotoGridCell.reuseIdentifier, for: indexPath)
    guard let photoCell = cell as? PhotoGridCell, let item = item(at: indexPath) else { return cell }
    photoCell.configure(item: item, columns: currentColumns, imageManager: photoCachingManager)
    photoCell.setSelectionMode(selectionMode, selected: selectedIds.contains(item.id))
    return photoCell
  }

  public func collectionView(
    _ collectionView: UICollectionView,
    viewForSupplementaryElementOfKind kind: String,
    at indexPath: IndexPath
  ) -> UICollectionReusableView {
    let view = collectionView.dequeueReusableSupplementaryView(
      ofKind: kind,
      withReuseIdentifier: PhotoGridHeaderView.reuseIdentifier,
      for: indexPath
    )
    guard let header = view as? PhotoGridHeaderView, sections.indices.contains(indexPath.section) else {
      return view
    }
    let section = sections[indexPath.section]
    header.configure(label: section.label, count: section.items.count)
    header.applyColors(label: headerLabelColor, count: headerCountColor)
    return header
  }

  public func collectionView(_ collectionView: UICollectionView, didSelectItemAt indexPath: IndexPath) {
    guard let item = item(at: indexPath) else { return }
    if selectionMode {
      selectedIds.insert(item.id)
      (collectionView.cellForItem(at: indexPath) as? PhotoGridCell)?.setSelectionMode(true, selected: true)
      dispatchSelectionChange()
    } else {
      collectionView.deselectItem(at: indexPath, animated: false)
      onPhotoPress(["id": item.id])
    }
  }

  public func collectionView(_ collectionView: UICollectionView, didDeselectItemAt indexPath: IndexPath) {
    guard selectionMode, let item = item(at: indexPath) else { return }
    selectedIds.remove(item.id)
    (collectionView.cellForItem(at: indexPath) as? PhotoGridCell)?.setSelectionMode(true, selected: false)
    if selectedIds.isEmpty {
      selectionMode = false
      setDragSelectionActive(false)
      applySelectedState()
    }
    dispatchSelectionChange()
  }

  public func scrollViewDidScroll(_ scrollView: UIScrollView) {
    if isPinchingGrid {
      needsScrollSideEffectsAfterScroll = true
      // Skip visible-ids dispatch during pinch — flushScrollSideEffects
      // handles it when the gesture ends.
      preheatWorkItem?.cancel()
      preheatWorkItem = nil
      return
    }
    if scrollView.isTracking || scrollView.isDragging || scrollView.isDecelerating {
      needsScrollSideEffectsAfterScroll = true
      // Do NOT dispatch visible IDs while the user is dragging or the
      // scroll is decelerating. The dispatch crosses the RN bridge,
      // triggers React re-renders + thumbnail prefetch effects, and the
      // resulting main-thread work stalls UIKit's deceleration physics —
      // causing the scroll to hard-stop instead of gliding smoothly.
      // flushScrollSideEffects() dispatches once at the final position
      // when scrollViewDidEndDecelerating / scrollViewDidEndDragging fires.
      preheatWorkItem?.cancel()
      preheatWorkItem = nil
      return
    }
    scheduleVisibleIdsDispatch()
    schedulePhotoKitPreheat()
  }

  public func scrollViewWillBeginDragging(_ scrollView: UIScrollView) {
    isScrollingWithMomentum = true
    visibleDispatchWorkItem?.cancel()
    visibleDispatchWorkItem = nil
    preheatWorkItem?.cancel()
    preheatWorkItem = nil
  }

  public func scrollViewDidEndDragging(_ scrollView: UIScrollView, willDecelerate decelerate: Bool) {
    if !decelerate {
      flushScrollSideEffects()
    } else {
      needsScrollSideEffectsAfterScroll = true
    }
  }

  public func scrollViewDidEndDecelerating(_ scrollView: UIScrollView) {
    flushScrollSideEffects()
  }
}

extension NativePhotosGridView: UICollectionViewDataSourcePrefetching {
  public func collectionView(_ collectionView: UICollectionView, prefetchItemsAt indexPaths: [IndexPath]) {
    let items = indexPaths.compactMap { item(at: $0) }
    RuntimeTrace.event("photos.native.prefetch.start", [
      "count": items.count,
      "columns": currentColumns
    ])
    let side = collectionView.bounds.width / CGFloat(max(currentColumns, 1))
    let targetSize = CGSize(width: side, height: side)
    let variant = Self.thumbnailVariant(forColumns: currentColumns)
    for item in items where !item.hideThumbnail {
      let fileId = item.id
      guard thumbnailPrefetchTasks[fileId] == nil else { continue }
      let task = Task(priority: .utility) { [weak self] in
        _ = try? await ThumbnailService.shared.getThumbnail(for: fileId, targetSize: targetSize, variant: variant)
        guard !Task.isCancelled else { return }
        await MainActor.run { [weak self] in
          self?.thumbnailPrefetchTasks[fileId] = nil
        }
      }
      thumbnailPrefetchTasks[fileId] = task
    }
  }

  public func collectionView(_ collectionView: UICollectionView, cancelPrefetchingForItemsAt indexPaths: [IndexPath]) {
    let items = indexPaths.compactMap { item(at: $0) }
    RuntimeTrace.event("photos.native.prefetch.cancel", ["count": items.count])
    for item in items {
      thumbnailPrefetchTasks.removeValue(forKey: item.id)?.cancel()
    }
  }
}

extension NativePhotosGridView: UIGestureRecognizerDelegate {
  public override func gestureRecognizerShouldBegin(_ gestureRecognizer: UIGestureRecognizer) -> Bool {
    if gestureRecognizer === selectionDragRecognizer {
      return selectionMode
    }
    return true
  }

  public func gestureRecognizer(_ gestureRecognizer: UIGestureRecognizer, shouldRecognizeSimultaneouslyWith otherGestureRecognizer: UIGestureRecognizer) -> Bool {
    if gestureRecognizer === selectionDragRecognizer || otherGestureRecognizer === selectionDragRecognizer {
      return false
    }
    return gestureRecognizer is UIPinchGestureRecognizer || otherGestureRecognizer is UIPinchGestureRecognizer
  }
}

private final class PhotoGridCell: UICollectionViewCell {
  struct Metrics {
    var sourceCacheHits = 0
    var fileCacheHits = 0
    var fileLoadStarts = 0
    var localAssetStarts = 0

    func delta(from start: Metrics) -> Metrics {
      Metrics(
        sourceCacheHits: sourceCacheHits - start.sourceCacheHits,
        fileCacheHits: fileCacheHits - start.fileCacheHits,
        fileLoadStarts: fileLoadStarts - start.fileLoadStarts,
        localAssetStarts: localAssetStarts - start.localAssetStarts
      )
    }
  }

  static let reuseIdentifier = "PhotoGridCell"
  private static var metrics = Metrics()

  private let imageView = UIImageView()
  private let originBadge = UIImageView(image: UIImage(systemName: "camera.fill"))
  private let videoBadge = UIImageView(image: UIImage(systemName: "play.fill"))
  private let lockGlyph = UIImageView(image: UIImage(systemName: "lock.fill"))
  private let selectionOverlay = UIView()
  private let selectionBadge = UIView()
  private let selectionCheck = UIImageView(image: UIImage(systemName: "checkmark"))
  private var representedId: String?
  private var inFlightLoadId: UUID?
  private var thumbnailLoadTask: Task<Void, Never>?
  /// Variant of the request in flight, and whether the image on screen is the small one.
  private var loadingVariant: String?
  private var showingSmall = false

  override init(frame: CGRect) {
    super.init(frame: frame)
    contentView.clipsToBounds = true

    imageView.contentMode = .scaleAspectFill
    imageView.clipsToBounds = true
    contentView.addSubview(imageView)

    originBadge.tintColor = UIColor(red: 0.09, green: 0.075, blue: 0.055, alpha: 1)
    originBadge.backgroundColor = UIColor(red: 0.965, green: 0.753, blue: 0.227, alpha: 1)
    originBadge.contentMode = .center
    originBadge.layer.cornerRadius = 4
    originBadge.clipsToBounds = true
    contentView.addSubview(originBadge)

    videoBadge.tintColor = .white
    videoBadge.backgroundColor = UIColor.black.withAlphaComponent(0.58)
    videoBadge.contentMode = .center
    videoBadge.layer.borderWidth = 0.5
    videoBadge.layer.borderColor = UIColor.white.withAlphaComponent(0.45).cgColor
    contentView.addSubview(videoBadge)

    // Flow iOS-core issue 3 — centred lock glyph over the neutral placeholder
    // for a locked file. Ink-3 grey, not amber (amber is reserved for
    // encryption state and primary actions).
    lockGlyph.tintColor = UIColor(white: 0.47, alpha: 1)
    lockGlyph.contentMode = .center
    lockGlyph.isHidden = true
    lockGlyph.isUserInteractionEnabled = false
    contentView.addSubview(lockGlyph)

    selectionOverlay.backgroundColor = UIColor(red: 0.965, green: 0.753, blue: 0.227, alpha: 0.25)
    selectionOverlay.layer.borderWidth = 2
    selectionOverlay.layer.borderColor = UIColor(red: 0.965, green: 0.753, blue: 0.227, alpha: 0.95).cgColor
    selectionOverlay.isUserInteractionEnabled = false
    contentView.addSubview(selectionOverlay)

    selectionBadge.layer.borderWidth = 2
    selectionBadge.layer.cornerRadius = 12
    selectionBadge.clipsToBounds = true
    selectionBadge.isUserInteractionEnabled = false
    contentView.addSubview(selectionBadge)

    selectionCheck.tintColor = UIColor(red: 0.09, green: 0.075, blue: 0.055, alpha: 1)
    selectionCheck.contentMode = .center
    selectionBadge.addSubview(selectionCheck)
  }

  required init?(coder: NSCoder) {
    fatalError("init(coder:) has not been implemented")
  }

  override func prepareForReuse() {
    super.prepareForReuse()
    thumbnailLoadTask?.cancel()
    thumbnailLoadTask = nil
    let previousId = representedId
    representedId = nil
    inFlightLoadId = nil
    // Keep imageView.image — the stale thumbnail acts as a placeholder until
    // configure() loads the correct one (same technique as Apple Photos).
    if let previousId {
      RuntimeTrace.event("photos.native.cell.prepare_for_reuse", ["fileId": previousId])
      Task {
        await ThumbnailService.shared.cancelPhotoKitRequest(for: previousId)
      }
    }
  }

  override func layoutSubviews() {
    super.layoutSubviews()
    imageView.frame = contentView.bounds
    selectionOverlay.frame = contentView.bounds
    originBadge.frame = CGRect(x: bounds.width - 20, y: bounds.height - 20, width: 16, height: 16)
    videoBadge.frame = CGRect(x: bounds.width - 27, y: 5, width: 22, height: 22)
    videoBadge.layer.cornerRadius = 11
    lockGlyph.frame = contentView.bounds
    selectionBadge.frame = CGRect(x: 6, y: 6, width: 24, height: 24)
    selectionCheck.frame = selectionBadge.bounds
  }

  func configure(
    item: NativePhotoGridItem,
    columns: Int,
    imageManager _: PHImageManager
  ) {
    let fileId = item.id
    let identifierChanged = representedId != fileId
    RuntimeTrace.event("photos.native.cell.configure", [
      "fileId": fileId,
      "identifierChanged": identifierChanged,
      "hasLocalAssetId": item.localAssetId != nil,
      "hasThumbnailUri": item.thumbnailUri != nil,
      "columns": columns
    ])
    if identifierChanged {
      thumbnailLoadTask?.cancel()
      thumbnailLoadTask = nil
      inFlightLoadId = nil
      loadingVariant = nil
      showingSmall = false
      imageView.image = nil
    }

    representedId = fileId
    contentView.backgroundColor = item.placeholderColor
    let showOverlay = columns <= 4
    originBadge.isHidden = !showOverlay || !item.isFromBackup
    videoBadge.isHidden = !item.isVideo
    lockGlyph.isHidden = !item.isLocked
    accessibilityIdentifier = item.isLocked ? "photo-tile-locked-\(fileId)" : nil

    if item.hideThumbnail {
      // Never load, and drop any image already shown — including the stale
      // image prepareForReuse deliberately keeps as a placeholder.
      thumbnailLoadTask?.cancel()
      thumbnailLoadTask = nil
      inFlightLoadId = nil
      imageView.image = nil
      RuntimeTrace.event("photos.native.cell.thumbnail_hidden", [
        "fileId": fileId,
        "isLocked": item.isLocked
      ])
      return
    }

    let cellSize = max(bounds.width, bounds.height)
    let targetSize = CGSize(width: cellSize, height: cellSize)

    let variant = NativePhotosGridView.thumbnailVariant(forColumns: columns)
    let upgrade = !identifierChanged
      && ThumbnailVariantPolicy.needsUpgrade(showingSmall: showingSmall, wanted: variant)

    if !identifierChanged, thumbnailLoadTask != nil {
      // A small request still running after the grid moved to medium density is
      // replaced; the reverse (medium running, grid dense again) is left alone.
      if loadingVariant == variant || variant != "medium" {
        RuntimeTrace.event("photos.native.cell.skip_duplicate_task", ["fileId": fileId])
        return
      }
      thumbnailLoadTask?.cancel()
      thumbnailLoadTask = nil
    }
    if !identifierChanged, imageView.image != nil, !upgrade {
      RuntimeTrace.event("photos.native.cell.skip_existing_image", ["fileId": fileId])
      return
    }

    let loadTaskId = UUID()
    inFlightLoadId = loadTaskId
    loadingVariant = variant

    let task = Task(priority: .utility) { [weak self] in
      do {
        let resolved = try await ThumbnailService.shared.getThumbnail(for: fileId, targetSize: targetSize, variant: variant)
        try Task.checkCancellation()
        let image = UIImage(contentsOfFile: resolved.fileURL.path)
        try Task.checkCancellation()
        await MainActor.run {
          guard
            !Task.isCancelled,
            let self,
            self.representedId == fileId,
            self.inFlightLoadId == loadTaskId
          else { return }
          if let image {
            // The previous (small) image stays up until this one is decoded: no blank flash.
            self.imageView.image = image
            self.showingSmall = resolved.source != .photoKit
              && resolved.fileURL.lastPathComponent.contains(".small.")
            RuntimeTrace.event("photos.native.cell.image_ready", [
              "fileId": fileId,
              "source": resolved.source.rawValue
            ])
          }
          self.thumbnailLoadTask = nil
          self.inFlightLoadId = nil
          self.loadingVariant = nil
        }
      } catch is CancellationError {
        // Reuse or prefetch cancellation; keep the current placeholder/image.
        RuntimeTrace.event("photos.native.cell.load_cancelled", ["fileId": fileId])
      } catch {
        RuntimeTrace.event("photos.native.cell.load_failed", [
          "fileId": fileId,
          "error": error.localizedDescription
        ])
        await MainActor.run {
          guard
            let self,
            self.representedId == fileId,
            self.inFlightLoadId == loadTaskId
          else { return }
          self.thumbnailLoadTask = nil
          self.inFlightLoadId = nil
          self.loadingVariant = nil
        }
      }
    }
    thumbnailLoadTask = task
  }

  func setSelectionMode(_ enabled: Bool, selected: Bool) {
    selectionOverlay.isHidden = !enabled || !selected
    selectionBadge.isHidden = !enabled
    selectionCheck.isHidden = !selected
    selectionBadge.layer.borderColor = (selected ? UIColor(red: 0.965, green: 0.753, blue: 0.227, alpha: 1) : UIColor.white.withAlphaComponent(0.8)).cgColor
    selectionBadge.backgroundColor = selected ? UIColor(red: 0.965, green: 0.753, blue: 0.227, alpha: 1) : UIColor.black.withAlphaComponent(0.35)
  }

  static func metricsSnapshot() -> Metrics {
    metrics
  }

}

private final class PhotoGridHeaderView: UICollectionReusableView {
  static let reuseIdentifier = "PhotoGridHeaderView"
  private static let minimumHeight: CGFloat = 44

  private let label = UILabel()
  private let count = UILabel()

  override init(frame: CGRect) {
    super.init(frame: frame)
    // 1322 — canvas Photos artboard: month headers are SF 20/700 sitting on
    // the background, not 13pt semibold chips.
    applyFonts()
    label.adjustsFontForContentSizeCategory = true
    count.adjustsFontForContentSizeCategory = true
    // Brand ink tokens as trait-aware fallback (light #2a2520 / dark #e8e6e3);
    // the RN side normally overrides via headerTextColor/headerCountColor so
    // the in-app appearance setting wins over the system trait.
    label.textColor = PhotoGridHeaderView.defaultLabelColor
    count.textColor = PhotoGridHeaderView.defaultCountColor
    addSubview(label)
    addSubview(count)
  }

  required init?(coder: NSCoder) {
    fatalError("init(coder:) has not been implemented")
  }

  override func traitCollectionDidChange(_ previousTraitCollection: UITraitCollection?) {
    super.traitCollectionDidChange(previousTraitCollection)
    guard previousTraitCollection?.preferredContentSizeCategory != traitCollection.preferredContentSizeCategory else {
      return
    }
    applyFonts()
    setNeedsLayout()
  }

  override func layoutSubviews() {
    super.layoutSubviews()
    label.sizeToFit()
    count.sizeToFit()
    if traitCollection.preferredContentSizeCategory.isAccessibilityCategory {
      label.frame.origin = CGPoint(x: 18, y: 6)
      count.frame.origin = CGPoint(x: 18, y: label.frame.maxY + 2)
    } else {
      label.frame.origin = CGPoint(x: 18, y: bounds.height - label.bounds.height - 6)
      count.frame.origin = CGPoint(x: label.frame.maxX + 8, y: bounds.height - count.bounds.height - 7)
    }
  }

  private func applyFonts() {
    label.font = Self.labelFont(compatibleWith: traitCollection)
    count.font = Self.countFont(compatibleWith: traitCollection)
  }

  private static func labelFont(compatibleWith traitCollection: UITraitCollection?) -> UIFont {
    UIFontMetrics(forTextStyle: .title3).scaledFont(
      for: UIFont.systemFont(ofSize: 20, weight: .bold),
      compatibleWith: traitCollection
    )
  }

  private static func countFont(compatibleWith traitCollection: UITraitCollection?) -> UIFont {
    UIFontMetrics(forTextStyle: .caption1).scaledFont(
      for: UIFont.systemFont(ofSize: 13, weight: .regular),
      compatibleWith: traitCollection
    )
  }

  static func preferredHeight(compatibleWith traitCollection: UITraitCollection?) -> CGFloat {
    let labelLineHeight = labelFont(compatibleWith: traitCollection).lineHeight
    let countLineHeight = countFont(compatibleWith: traitCollection).lineHeight
    if traitCollection?.preferredContentSizeCategory.isAccessibilityCategory == true {
      return ceil(6 + labelLineHeight + 2 + countLineHeight + 7)
    }
    return max(minimumHeight, ceil(max(labelLineHeight, countLineHeight) + 13))
  }

  func configure(label: String, count: Int) {
    self.label.text = label
    self.count.text = "\(count) \(count == 1 ? "item" : "items")"
    setNeedsLayout()
  }

  func applyColors(label: UIColor?, count: UIColor?) {
    self.label.textColor = label ?? PhotoGridHeaderView.defaultLabelColor
    self.count.textColor = count ?? PhotoGridHeaderView.defaultCountColor
  }

  static let defaultLabelColor = UIColor { trait in
    trait.userInterfaceStyle == .dark
      ? UIColor(red: 232 / 255, green: 230 / 255, blue: 227 / 255, alpha: 1)
      : UIColor(red: 42 / 255, green: 37 / 255, blue: 32 / 255, alpha: 1)
  }

  static let defaultCountColor = UIColor { trait in
    trait.userInterfaceStyle == .dark
      ? UIColor(red: 138 / 255, green: 134 / 255, blue: 127 / 255, alpha: 1)
      : UIColor(red: 138 / 255, green: 134 / 255, blue: 127 / 255, alpha: 0.9)
  }
}

private extension UIColor {
  convenience init?(hexString: String?) {
    guard var raw = hexString?.trimmingCharacters(in: .whitespacesAndNewlines), !raw.isEmpty else {
      return nil
    }
    if raw.hasPrefix("#") {
      raw.removeFirst()
    }
    guard raw.count == 6, let value = Int(raw, radix: 16) else {
      return nil
    }
    self.init(
      red: CGFloat((value >> 16) & 0xff) / 255,
      green: CGFloat((value >> 8) & 0xff) / 255,
      blue: CGFloat(value & 0xff) / 255,
      alpha: 1
    )
  }
}

private extension PHFetchResult where ObjectType == PHAsset {
  func objects() -> [PHAsset] {
    var assets: [PHAsset] = []
    enumerateObjects { asset, _, _ in
      assets.append(asset)
    }
    return assets
  }
}
