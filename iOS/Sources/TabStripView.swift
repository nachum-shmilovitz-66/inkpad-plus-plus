import UIKit

/// The document tabs (MAC-101), as upstream's tab bar: one tab per open document, the active one
/// highlighted, "•" while modified and 🔒 while read-only (TabTitle), a close button on each, a
/// long press for the tab's menu, and drag to reorder. On iPhone it scrolls sideways.
final class TabStripView: UIView, UICollectionViewDataSource, UICollectionViewDelegate,
                          UICollectionViewDragDelegate, UICollectionViewDropDelegate {
    struct Tab: Equatable {
        var label: String
        var path: String?
    }

    var onSelect: (Int) -> Void = { _ in }
    var onClose: (Int) -> Void = { _ in }
    var onMove: (_ from: Int, _ to: Int) -> Void = { _, _ in }
    var menuForTab: (Int) -> UIMenu? = { _ in nil }

    private(set) var tabs: [Tab] = []
    private(set) var activeIndex: Int?
    let collection: UICollectionView

    override init(frame: CGRect) {
        let layout = UICollectionViewFlowLayout()
        layout.scrollDirection = .horizontal
        layout.estimatedItemSize = UICollectionViewFlowLayout.automaticSize
        layout.minimumInteritemSpacing = 0
        layout.minimumLineSpacing = 0
        collection = UICollectionView(frame: .zero, collectionViewLayout: layout)
        super.init(frame: frame)
        backgroundColor = .secondarySystemBackground
        collection.backgroundColor = .clear
        collection.showsHorizontalScrollIndicator = false
        collection.dataSource = self
        collection.delegate = self
        collection.dragDelegate = self
        collection.dropDelegate = self
        collection.dragInteractionEnabled = true
        collection.register(TabCell.self, forCellWithReuseIdentifier: TabCell.id)
        collection.translatesAutoresizingMaskIntoConstraints = false
        collection.accessibilityIdentifier = "tabs"
        addSubview(collection)
        let border = UIView()
        border.backgroundColor = .separator
        border.translatesAutoresizingMaskIntoConstraints = false
        addSubview(border)
        NSLayoutConstraint.activate([
            collection.topAnchor.constraint(equalTo: topAnchor),
            collection.bottomAnchor.constraint(equalTo: bottomAnchor),
            collection.leadingAnchor.constraint(equalTo: safeAreaLayoutGuide.leadingAnchor),
            collection.trailingAnchor.constraint(equalTo: safeAreaLayoutGuide.trailingAnchor),
            border.leadingAnchor.constraint(equalTo: leadingAnchor),
            border.trailingAnchor.constraint(equalTo: trailingAnchor),
            border.bottomAnchor.constraint(equalTo: bottomAnchor),
            border.heightAnchor.constraint(equalToConstant: 1 / UIScreen.main.scale),
            heightAnchor.constraint(equalToConstant: 36),
        ])
    }

    required init?(coder: NSCoder) { fatalError("not used") }

    func show(_ tabs: [Tab], active: Int?) {
        let structural = tabs.count != self.tabs.count
        self.tabs = tabs
        activeIndex = active
        if structural {
            collection.reloadData()
        } else {
            for cell in collection.visibleCells {
                guard let cell = cell as? TabCell, let index = collection.indexPath(for: cell)?.item else { continue }
                configure(cell, at: index)
            }
            collection.collectionViewLayout.invalidateLayout()
        }
        if let active, tabs.indices.contains(active) {
            collection.layoutIfNeeded()
            collection.scrollToItem(at: IndexPath(item: active, section: 0), at: .centeredHorizontally, animated: false)
        }
    }

    private func configure(_ cell: TabCell, at index: Int) {
        cell.configure(label: tabs[index].label, isActive: index == activeIndex)
        cell.onClose = { [weak self, weak cell] in
            guard let self, let cell, let index = self.collection.indexPath(for: cell)?.item else { return }
            self.onClose(index)
        }
    }

    // MARK: - Data source and delegate

    func collectionView(_ collectionView: UICollectionView, numberOfItemsInSection section: Int) -> Int { tabs.count }

    func collectionView(_ collectionView: UICollectionView, cellForItemAt indexPath: IndexPath) -> UICollectionViewCell {
        let cell = collectionView.dequeueReusableCell(withReuseIdentifier: TabCell.id, for: indexPath) as! TabCell
        configure(cell, at: indexPath.item)
        return cell
    }

    func collectionView(_ collectionView: UICollectionView, didSelectItemAt indexPath: IndexPath) {
        onSelect(indexPath.item)
    }

    func collectionView(_ collectionView: UICollectionView, contextMenuConfigurationForItemsAt indexPaths: [IndexPath],
                        point: CGPoint) -> UIContextMenuConfiguration? {
        guard let index = indexPaths.first?.item else { return nil }
        return UIContextMenuConfiguration(identifier: nil, previewProvider: nil) { [weak self] _ in self?.menuForTab(index) }
    }

    // MARK: - Reordering

    func collectionView(_ collectionView: UICollectionView, itemsForBeginning session: UIDragSession,
                        at indexPath: IndexPath) -> [UIDragItem] {
        let item = UIDragItem(itemProvider: NSItemProvider(object: tabs[indexPath.item].label as NSString))
        item.localObject = indexPath.item
        return [item]
    }

    func collectionView(_ collectionView: UICollectionView, dropSessionDidUpdate session: UIDropSession,
                        withDestinationIndexPath destinationIndexPath: IndexPath?) -> UICollectionViewDropProposal {
        guard session.localDragSession != nil else { return UICollectionViewDropProposal(operation: .forbidden) }
        return UICollectionViewDropProposal(operation: .move, intent: .insertAtDestinationIndexPath)
    }

    func collectionView(_ collectionView: UICollectionView, performDropWith coordinator: UICollectionViewDropCoordinator) {
        guard let item = coordinator.items.first, let source = item.sourceIndexPath,
              let destination = coordinator.destinationIndexPath else { return }
        let to = min(destination.item, tabs.count - 1)
        guard to != source.item else { return }
        onMove(source.item, to)
        coordinator.drop(item.dragItem, toItemAt: IndexPath(item: to, section: 0))
    }
}

private final class TabCell: UICollectionViewCell {
    static let id = "tab"
    private let title = UILabel()
    private let close = UIButton(type: .system)
    var onClose: () -> Void = {}

    override init(frame: CGRect) {
        super.init(frame: frame)
        title.font = .systemFont(ofSize: 13)
        title.lineBreakMode = .byTruncatingMiddle
        close.setImage(UIImage(systemName: "xmark", withConfiguration: UIImage.SymbolConfiguration(pointSize: 10, weight: .semibold)),
                       for: .normal)
        close.tintColor = .secondaryLabel
        close.accessibilityLabel = "Close Tab"
        close.addAction(UIAction { [weak self] _ in self?.onClose() }, for: .touchUpInside)
        let stack = UIStackView(arrangedSubviews: [title, close])
        stack.spacing = 6
        stack.alignment = .center
        stack.translatesAutoresizingMaskIntoConstraints = false
        contentView.addSubview(stack)
        let separator = UIView()
        separator.backgroundColor = .separator
        separator.translatesAutoresizingMaskIntoConstraints = false
        contentView.addSubview(separator)
        NSLayoutConstraint.activate([
            stack.leadingAnchor.constraint(equalTo: contentView.leadingAnchor, constant: 12),
            stack.trailingAnchor.constraint(equalTo: contentView.trailingAnchor, constant: -8),
            stack.centerYAnchor.constraint(equalTo: contentView.centerYAnchor),
            contentView.heightAnchor.constraint(equalToConstant: 36),
            title.widthAnchor.constraint(lessThanOrEqualToConstant: 220),
            close.widthAnchor.constraint(equalToConstant: 22),
            close.heightAnchor.constraint(equalToConstant: 22),
            separator.trailingAnchor.constraint(equalTo: contentView.trailingAnchor),
            separator.widthAnchor.constraint(equalToConstant: 1 / UIScreen.main.scale),
            separator.topAnchor.constraint(equalTo: contentView.topAnchor, constant: 8),
            separator.bottomAnchor.constraint(equalTo: contentView.bottomAnchor, constant: -8),
        ])
    }

    required init?(coder: NSCoder) { fatalError("not used") }

    func configure(label: String, isActive: Bool) {
        title.text = label
        title.textColor = isActive ? .label : .secondaryLabel
        title.font = .systemFont(ofSize: 13, weight: isActive ? .semibold : .regular)
        contentView.backgroundColor = isActive ? .systemBackground : .clear
        accessibilityLabel = label
        accessibilityTraits = isActive ? [.button, .selected] : .button
        isAccessibilityElement = false
    }
}
